package in.jolt.internal.http2;

import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.JoltConfig;
import in.jolt.Request;
import in.jolt.Response;
import in.jolt.internal.http.ConnectionHandler;
import in.jolt.internal.http.Replies;
import in.jolt.internal.http.TrustedProxies;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * Serves one HTTP/2 connection: this thread reads frames, each request runs on its own thread. At
 * most {@value Http2#MAX_STREAMS} streams hold a slot; a slot frees only when its handler returns.
 */
public final class Http2Connection {

    private static final System.Logger LOG = System.getLogger("in.jolt");
    private static final long SECOND = 1_000_000_000L;

    final JoltConfig config;
    final ConnectionHandler.Dispatcher dispatcher;
    final FrameWriter frames;
    private final Socket socket;
    private final InputStream in;
    private final TrustedProxies trusted;
    private final Executor executor;
    private final BooleanSupplier draining;
    private final IntConsumer activity;
    private final boolean tls;
    private final String peer;
    private final HpackDecoder decoder;
    private final long heldBudget;
    private final long readTimeoutNanos;
    private final Map<Integer, Http2Stream> streams = new ConcurrentHashMap<>();
    private final Set<Http2Stream> running = ConcurrentHashMap.newKeySet();
    private final Semaphore slots = new Semaphore(Http2.MAX_STREAMS);
    private final AtomicInteger inUse = new AtomicInteger();
    private final ReentrantLock activityLock = new ReentrantLock();
    private final ReentrantLock resetLock = new ReentrantLock();
    private final ArrayDeque<Integer> resetOrder = new ArrayDeque<>();
    private final Set<Integer> resetIds = new HashSet<>();
    private final AtomicBoolean goAwaySent = new AtomicBoolean();
    private final byte[] payload = new byte[Http2.FRAME_SIZE];
    private final byte[] head = new byte[8];

    private final ReentrantLock windowLock = new ReentrantLock();
    private final Condition windowOpened = windowLock.newCondition();
    private long sendWindow = Http2.DEFAULT_WINDOW;
    private long initialSendWindow = Http2.DEFAULT_WINDOW;
    private long recvWindow = Http2.DEFAULT_WINDOW;
    private long held;
    private long owed;
    private long pendingCredit;
    private boolean closed;

    private volatile int lastStreamId;
    private int accepted;
    private boolean settingsReceived;
    private boolean settingsAcked;
    private volatile boolean peerGoingAway;
    private int blockStream;
    private int blockFlags;
    private ByteArrayOutputStream block;
    private long resetStart;
    private int resets;
    private long unproductiveStart;
    private int unproductive;

    public Http2Connection(
            Socket socket,
            InputStream in,
            OutputStream out,
            JoltConfig config,
            ConnectionHandler.Dispatcher dispatcher,
            TrustedProxies trusted,
            Executor executor,
            BooleanSupplier draining,
            IntConsumer activeStreams,
            boolean tls) {
        this.socket = socket;
        this.in = in;
        this.frames = new FrameWriter(out);
        this.config = config;
        this.dispatcher = dispatcher;
        this.trusted = trusted;
        this.executor = executor;
        this.draining = draining;
        this.activity = activeStreams;
        this.tls = tls;
        var address = socket.getInetAddress();
        this.peer = address == null ? null : address.getHostAddress();
        this.decoder = new HpackDecoder(Http2.TABLE_SIZE, config.maxHeaderBytes());
        this.heldBudget = 2L * config.maxBodyBytes();
        this.readTimeoutNanos = config.readTimeout().toNanos();
    }

    /** Reads frames until the connection ends; the socket is closed by the caller. */
    public void run() {
        active(0);
        try {
            frames.settings(
                    Http2.SETTINGS_MAX_CONCURRENT_STREAMS,
                    Http2.MAX_STREAMS,
                    Http2.SETTINGS_INITIAL_WINDOW_SIZE,
                    Http2.DEFAULT_WINDOW,
                    Http2.SETTINGS_MAX_FRAME_SIZE,
                    Http2.FRAME_SIZE,
                    Http2.SETTINGS_MAX_HEADER_LIST_SIZE,
                    config.maxHeaderBytes());
            boolean open = true;
            while (open) {
                open = readFrame();
            }
        } catch (Http2Exception e) {
            LOG.log(System.Logger.Level.DEBUG, "HTTP/2 connection error: " + e.getMessage());
            try {
                frames.goAway(lastStreamId, e.errorCode());
            } catch (IOException ignored) {
                LOG.log(System.Logger.Level.DEBUG, "GOAWAY not sent", ignored);
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "HTTP/2 connection ended", e);
        } finally {
            teardown();
        }
    }

    /** False when the connection should end quietly. */
    private boolean readFrame() throws IOException, Http2Exception {
        socket.setSoTimeout(waitMillis());
        int first;
        try {
            first = in.read();
        } catch (SocketTimeoutException e) {
            return onTimeout();
        }
        if (first < 0) {
            return false;
        }
        socket.setSoTimeout((int) config.readTimeout().toMillis());
        byte[] h = head;
        readFully(h, 8);
        int length = (first << 16) | ((h[0] & 0xff) << 8) | (h[1] & 0xff);
        int type = h[2] & 0xff;
        int flags = h[3] & 0xff;
        int id =
                ((h[4] & 0x7f) << 24)
                        | ((h[5] & 0xff) << 16)
                        | ((h[6] & 0xff) << 8)
                        | (h[7] & 0xff);
        if (length > Http2.FRAME_SIZE) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "Frame of " + length + " bytes");
        }
        readFully(payload, length);
        if (!settingsReceived && (type != Http2.SETTINGS || (flags & Http2.FLAG_ACK) != 0)) {
            throw error(Http2Exception.PROTOCOL_ERROR, "First frame must be SETTINGS");
        }
        if (blockStream != 0 && (type != Http2.CONTINUATION || id != blockStream)) {
            throw error(Http2Exception.PROTOCOL_ERROR, "Header block interrupted");
        }
        switch (type) {
            case Http2.DATA -> onData(flags, id, length);
            case Http2.HEADERS -> onHeaders(flags, id, length);
            case Http2.PRIORITY -> onPriority(id, length);
            case Http2.RST_STREAM -> onReset(id, length);
            case Http2.SETTINGS -> onSettings(flags, id, length);
            case Http2.PUSH_PROMISE -> throw error(Http2Exception.PROTOCOL_ERROR, "PUSH_PROMISE");
            case Http2.PING -> onPing(flags, id, length);
            case Http2.GOAWAY -> {
                return onGoAway(id, length);
            }
            case Http2.WINDOW_UPDATE -> onWindowUpdate(id, length);
            case Http2.CONTINUATION -> onContinuation(flags, id, length);
            default -> unproductive();
        }
        expireUploads(readTimeoutNanos);
        return true;
    }

    private int waitMillis() {
        if (blockStream != 0 || receiving()) {
            return (int) config.readTimeout().toMillis();
        }
        return (int) config.keepAliveTimeout().toMillis();
    }

    private boolean receiving() {
        for (Http2Stream s : streams.values()) {
            if (!s.endStreamReceived) {
                return true;
            }
        }
        return false;
    }

    /** A stalled header block ends the connection; stalled uploads only lose their stream. */
    private boolean onTimeout() throws IOException {
        if (blockStream == 0 && receiving()) {
            expireUploads(0);
            return true;
        }
        if (blockStream == 0 && inUse.get() > 0) {
            if (draining.getAsBoolean()) {
                goAway();
            }
            return true;
        }
        frames.goAway(lastStreamId, Http2Exception.NO_ERROR);
        return false;
    }

    /** Resets uploads that sent nothing for {@code idleNanos}; other streams keep running. */
    private void expireUploads(long idleNanos) throws IOException {
        long now = System.nanoTime();
        for (Http2Stream s : streams.values()) {
            if (!s.endStreamReceived && now - s.lastActive >= idleNanos) {
                reset(s, s.received == 0 ? Http2Exception.REFUSED_STREAM : Http2Exception.CANCEL);
            }
        }
    }

    private void onData(int flags, int id, int length) throws IOException, Http2Exception {
        if (id == 0) {
            throw error(Http2Exception.PROTOCOL_ERROR, "DATA on stream 0");
        }
        int off = 0;
        int end = length;
        if ((flags & Http2.FLAG_PADDED) != 0) {
            if (length == 0 || (payload[0] & 0xff) >= length) {
                throw error(Http2Exception.PROTOCOL_ERROR, "Padding exceeds payload");
            }
            off = 1;
            end = length - (payload[0] & 0xff);
        }
        windowLock.lock();
        try {
            if (length > recvWindow) {
                throw error(Http2Exception.FLOW_CONTROL_ERROR, "Connection window exceeded");
            }
            recvWindow -= length;
        } finally {
            windowLock.unlock();
        }
        boolean endStream = (flags & Http2.FLAG_END_STREAM) != 0;
        int data = end - off;
        Http2Stream s = streams.get(id);
        if (s == null) {
            if (id > lastStreamId) {
                throw error(Http2Exception.PROTOCOL_ERROR, "DATA on idle stream");
            }
            if (!wasReset(id)) {
                unproductive();
            }
        } else if (s.endStreamReceived) {
            reset(s, Http2Exception.STREAM_CLOSED);
        } else if (length > s.recvWindow) {
            reset(s, Http2Exception.FLOW_CONTROL_ERROR);
        } else {
            s.recvWindow -= length;
            s.lastActive = System.nanoTime();
            if (!s.discarding) {
                take(s, off, data, endStream, length);
            }
            if (s.reset) {
                unproductive();
            } else if (endStream) {
                endStream(s);
            } else if (data == 0) {
                unproductive();
            }
        }
        credit(length);
        breakStall();
    }

    private void take(Http2Stream s, int off, int data, boolean endStream, int length)
            throws IOException {
        s.received += data;
        if (s.declared >= 0 && s.received > s.declared) {
            reset(s, Http2Exception.PROTOCOL_ERROR);
            return;
        }
        if (s.received > config.maxBodyBytes()) {
            s.endStreamReceived = endStream;
            refuseBody(s);
            return;
        }
        s.body.write(payload, off, data);
        s.heldBytes += data;
        windowLock.lock();
        try {
            held += data;
        } finally {
            windowLock.unlock();
        }
        if (!endStream && length > 0) {
            s.uncredited += length;
            if (s.uncredited >= Http2.DEFAULT_WINDOW / 2) {
                s.recvWindow += s.uncredited;
                frames.windowUpdate(s.id, s.uncredited);
                s.uncredited = 0;
            }
        }
    }

    private void refuseBody(Http2Stream s) {
        s.discarding = true;
        long bytes = s.heldBytes;
        s.heldBytes = 0;
        s.body = null;
        release(bytes);
        reply(s, HttpStatus.PAYLOAD_TOO_LARGE.code(), "Body too large");
    }

    /**
     * Returns connection window in batches of half a window; while buffered bodies exceed the
     * budget the credit is owed until a stream finishes.
     */
    private void credit(int length) throws IOException {
        if (length == 0) {
            return;
        }
        long send;
        windowLock.lock();
        try {
            if (held >= heldBudget) {
                owed += length + pendingCredit;
                pendingCredit = 0;
                return;
            }
            pendingCredit += length;
            if (pendingCredit < Http2.DEFAULT_WINDOW / 2) {
                return;
            }
            send = pendingCredit;
            pendingCredit = 0;
            recvWindow += send;
        } finally {
            windowLock.unlock();
        }
        frames.windowUpdate(0, (int) send);
    }

    /**
     * Refuses the youngest unfinished upload while the server withholds connection credit and the
     * window is nearly used, so one upload cannot stall the others until a timeout.
     */
    private void breakStall() throws IOException {
        while (true) {
            windowLock.lock();
            try {
                if (owed == 0 || recvWindow >= Http2.FRAME_SIZE) {
                    return;
                }
            } finally {
                windowLock.unlock();
            }
            Http2Stream youngest = null;
            for (Http2Stream s : streams.values()) {
                if (!s.endStreamReceived
                        && !s.discarding
                        && (youngest == null || s.id > youngest.id)) {
                    youngest = s;
                }
            }
            if (youngest == null) {
                return;
            }
            reset(youngest, Http2Exception.REFUSED_STREAM);
        }
    }

    private void onHeaders(int flags, int id, int length) throws IOException, Http2Exception {
        if (id == 0 || (id & 1) == 0) {
            throw error(Http2Exception.PROTOCOL_ERROR, "HEADERS on stream " + id);
        }
        int off = 0;
        int end = length;
        if ((flags & Http2.FLAG_PADDED) != 0) {
            if (length == 0) {
                throw error(Http2Exception.PROTOCOL_ERROR, "Missing pad length");
            }
            off = 1;
            end -= payload[0] & 0xff;
        }
        if ((flags & Http2.FLAG_PRIORITY) != 0) {
            off += 5;
        }
        if (end < off) {
            throw error(Http2Exception.PROTOCOL_ERROR, "Padding exceeds payload");
        }
        if (!streams.containsKey(id) && id <= lastStreamId && !wasReset(id)) {
            throw error(Http2Exception.PROTOCOL_ERROR, "Stream id did not increase");
        }
        blockStream = id;
        blockFlags = flags;
        block = new ByteArrayOutputStream(end - off);
        append(off, end - off);
        if ((flags & Http2.FLAG_END_HEADERS) != 0) {
            headerBlock();
        }
    }

    private void onContinuation(int flags, int id, int length) throws IOException, Http2Exception {
        if (blockStream == 0 || id != blockStream) {
            throw error(Http2Exception.PROTOCOL_ERROR, "Unexpected CONTINUATION");
        }
        if (length == 0 && (flags & Http2.FLAG_END_HEADERS) == 0) {
            unproductive();
        }
        append(0, length);
        if ((flags & Http2.FLAG_END_HEADERS) != 0) {
            headerBlock();
        }
    }

    private void append(int off, int len) throws Http2Exception {
        if (block.size() + len > config.maxHeaderBytes()) {
            throw error(Http2Exception.ENHANCE_YOUR_CALM, "Header block too large");
        }
        block.write(payload, off, len);
    }

    private void headerBlock() throws IOException, Http2Exception {
        int id = blockStream;
        boolean endStream = (blockFlags & Http2.FLAG_END_STREAM) != 0;
        byte[] bytes = block.toByteArray();
        blockStream = 0;
        block = null;
        List<Map.Entry<String, String>> fields = null;
        try {
            fields = decoder.decode(bytes);
        } catch (Http2Exception e) {
            if (!e.headerListTooLarge()) {
                throw e;
            }
        }
        Http2Stream s = streams.get(id);
        if (s != null) {
            if (s.endStreamReceived) {
                reset(s, Http2Exception.STREAM_CLOSED);
            } else if (!endStream) {
                reset(s, Http2Exception.PROTOCOL_ERROR);
            } else {
                endStream(s);
            }
            return;
        }
        if (id <= lastStreamId) {
            return;
        }
        lastStreamId = id;
        open(id, fields, endStream);
    }

    private void open(int id, List<Map.Entry<String, String>> fields, boolean endStream)
            throws IOException, Http2Exception {
        if (draining.getAsBoolean()) {
            goAway();
        }
        if (goAwaySent.get() || peerGoingAway || !slots.tryAcquire()) {
            rst(id, Http2Exception.REFUSED_STREAM);
            unproductive();
            return;
        }
        Http2Stream s;
        windowLock.lock();
        try {
            s = new Http2Stream(this, id, initialSendWindow);
        } finally {
            windowLock.unlock();
        }
        s.lastActive = System.nanoTime();
        streams.put(id, s);
        active(1);
        if (++accepted >= config.maxRequestsPerConnection()) {
            goAway();
        }
        s.endStreamReceived = endStream;
        if (fields == null) {
            s.discarding = true;
            reply(s, HttpStatus.HEADER_FIELDS_TOO_LARGE.code(), "Headers too large");
            return;
        }
        s.fields = fields;
        for (Map.Entry<String, String> f : fields) {
            if (f.getKey().equals(":method")) {
                s.head = f.getValue().equals("HEAD");
            }
        }
        try {
            s.declared = Http2Request.contentLength(fields);
        } catch (Http2Exception e) {
            reset(s, Http2Exception.PROTOCOL_ERROR);
            return;
        }
        if (s.declared > config.maxBodyBytes()) {
            s.discarding = true;
            reply(s, HttpStatus.PAYLOAD_TOO_LARGE.code(), "Body too large");
            return;
        }
        if (endStream) {
            endStream(s);
            return;
        }
        s.body = new ByteArrayOutputStream();
        if (s.declared > 0 && expectsContinue(fields)) {
            frames.headers(id, List.of(Map.entry(":status", "100")), false);
        }
    }

    private static boolean expectsContinue(List<Map.Entry<String, String>> fields) {
        for (Map.Entry<String, String> f : fields) {
            if (f.getKey().equals("expect") && f.getValue().equalsIgnoreCase("100-continue")) {
                return true;
            }
        }
        return false;
    }

    private void endStream(Http2Stream s) throws IOException {
        s.endStreamReceived = true;
        if (s.discarding) {
            return;
        }
        long received = s.received;
        if (s.declared >= 0 && s.declared != received) {
            reset(s, Http2Exception.PROTOCOL_ERROR);
            return;
        }
        byte[] body = s.body == null ? new byte[0] : s.body.toByteArray();
        s.body = null;
        Request req;
        try {
            req = Http2Request.toRequest(s.fields, body, peer, tls, trusted, config);
        } catch (Http2Exception e) {
            reset(s, Http2Exception.PROTOCOL_ERROR);
            return;
        } catch (HttpException e) {
            reply(s, e.status(), e.getMessage());
            return;
        }
        s.fields = null;
        submit(s, () -> s.dispatch(req));
    }

    private void reply(Http2Stream s, int status, String message) {
        Response res =
                Replies.error(new Response(config.jsonMapper()), status, message, config, null);
        submit(s, () -> s.reply(res));
    }

    private void submit(Http2Stream s, Runnable task) {
        s.dispatched = true;
        running.add(s);
        try {
            executor.execute(
                    () -> {
                        try {
                            task.run();
                        } finally {
                            finish(s);
                        }
                    });
        } catch (RejectedExecutionException e) {
            running.remove(s);
            s.dispatched = false;
            try {
                reset(s, Http2Exception.REFUSED_STREAM);
            } catch (IOException ignored) {
                LOG.log(System.Logger.Level.DEBUG, "RST_STREAM not sent", ignored);
            }
        }
    }

    private void finish(Http2Stream s) {
        if (!s.endStreamReceived) {
            remember(s.id);
        }
        streams.remove(s.id, s);
        running.remove(s);
        end(s);
    }

    /** Frees the stream's slot and buffered bytes once. */
    private void end(Http2Stream s) {
        if (!s.released.compareAndSet(false, true)) {
            return;
        }
        release(s.heldBytes);
        slots.release();
        int n = active(-1);
        if (n == 0 && (draining.getAsBoolean() || goAwaySent.get() || peerGoingAway)) {
            goAway();
            halfClose();
        }
    }

    private int active(int delta) {
        activityLock.lock();
        try {
            int n = inUse.addAndGet(delta);
            activity.accept(n);
            return n;
        } finally {
            activityLock.unlock();
        }
    }

    private void release(long bytes) {
        long credit = 0;
        windowLock.lock();
        try {
            held -= bytes;
            if (held < heldBudget && owed > 0) {
                credit = owed;
                owed = 0;
                recvWindow += credit;
            }
        } finally {
            windowLock.unlock();
        }
        if (credit > 0) {
            try {
                frames.windowUpdate(0, (int) credit);
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "WINDOW_UPDATE not sent", e);
            }
        }
    }

    private void goAway() {
        if (goAwaySent.compareAndSet(false, true)) {
            try {
                frames.goAway(lastStreamId, Http2Exception.NO_ERROR);
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "GOAWAY not sent", e);
            }
        }
    }

    private void halfClose() {
        try {
            socket.shutdownOutput();
        } catch (IOException | UnsupportedOperationException e) {
            closeSocket();
        }
    }

    /**
     * Sends RST_STREAM and forgets the stream; a running handler keeps its slot until it returns.
     */
    private void reset(Http2Stream s, int code) throws IOException {
        rst(s.id, code);
        cancel(s);
    }

    /** Sends RST_STREAM and remembers the id, so frames the peer already sent are ignored. */
    void rst(int id, int code) throws IOException {
        remember(id);
        frames.rst(id, code);
    }

    private void remember(int id) {
        resetLock.lock();
        try {
            if (resetIds.add(id)) {
                resetOrder.add(id);
                if (resetOrder.size() > Http2.RECENT_RESETS) {
                    resetIds.remove(resetOrder.poll());
                }
            }
        } finally {
            resetLock.unlock();
        }
    }

    private boolean wasReset(int id) {
        resetLock.lock();
        try {
            return resetIds.contains(id);
        } finally {
            resetLock.unlock();
        }
    }

    private void cancel(Http2Stream s) {
        s.markReset();
        streams.remove(s.id, s);
        if (!s.dispatched) {
            end(s);
        }
    }

    private void onPriority(int id, int length) throws Http2Exception {
        if (id == 0) {
            throw error(Http2Exception.PROTOCOL_ERROR, "PRIORITY on stream 0");
        }
        if (length != 5) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "PRIORITY length " + length);
        }
        unproductive();
    }

    private void onReset(int id, int length) throws Http2Exception {
        if (length != 4) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "RST_STREAM length " + length);
        }
        if (id == 0 || id > lastStreamId) {
            throw error(Http2Exception.PROTOCOL_ERROR, "RST_STREAM on idle stream " + id);
        }
        long now = System.nanoTime();
        if (now - resetStart > SECOND) {
            resetStart = now;
            resets = 0;
        }
        if (++resets > Http2.MAX_RESETS_PER_SECOND) {
            throw error(Http2Exception.ENHANCE_YOUR_CALM, "Too many stream resets");
        }
        Http2Stream s = streams.get(id);
        if (s != null) {
            cancel(s);
        }
    }

    private void onSettings(int flags, int id, int length) throws IOException, Http2Exception {
        if (id != 0) {
            throw error(Http2Exception.PROTOCOL_ERROR, "SETTINGS on a stream");
        }
        if ((flags & Http2.FLAG_ACK) != 0) {
            if (length != 0) {
                throw error(Http2Exception.FRAME_SIZE_ERROR, "SETTINGS ACK with payload");
            }
            if (!settingsAcked) {
                settingsAcked = true;
                decoder.setMaxTableSize(Http2.TABLE_SIZE);
            }
            unproductive();
            return;
        }
        if (length % 6 != 0) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "SETTINGS length " + length);
        }
        if (settingsReceived) {
            unproductive();
        }
        settingsReceived = true;
        for (int at = 0; at < length; at += 6) {
            int key = ((payload[at] & 0xff) << 8) | (payload[at + 1] & 0xff);
            long value =
                    ((payload[at + 2] & 0xffL) << 24)
                            | ((payload[at + 3] & 0xff) << 16)
                            | ((payload[at + 4] & 0xff) << 8)
                            | (payload[at + 5] & 0xff);
            switch (key) {
                case Http2.SETTINGS_HEADER_TABLE_SIZE -> frames.headerTableSize(value);
                case Http2.SETTINGS_ENABLE_PUSH -> {
                    if (value > 1) {
                        throw error(Http2Exception.PROTOCOL_ERROR, "ENABLE_PUSH " + value);
                    }
                }
                case Http2.SETTINGS_INITIAL_WINDOW_SIZE -> initialWindow(value);
                case Http2.SETTINGS_MAX_FRAME_SIZE -> {
                    if (value < Http2.FRAME_SIZE || value > Http2.MAX_FRAME_SIZE_LIMIT) {
                        throw error(Http2Exception.PROTOCOL_ERROR, "MAX_FRAME_SIZE " + value);
                    }
                }
                default -> {
                    // MAX_CONCURRENT_STREAMS and MAX_HEADER_LIST_SIZE do not limit a server
                    // that never pushes; unknown settings are ignored
                }
            }
        }
        frames.settingsAck();
    }

    private void initialWindow(long value) throws Http2Exception {
        if (value > Http2.MAX_WINDOW) {
            throw error(Http2Exception.FLOW_CONTROL_ERROR, "INITIAL_WINDOW_SIZE " + value);
        }
        windowLock.lock();
        try {
            long delta = value - initialSendWindow;
            for (Http2Stream s : streams.values()) {
                if (s.sendWindow + delta > Http2.MAX_WINDOW) {
                    throw error(Http2Exception.FLOW_CONTROL_ERROR, "Stream window overflow");
                }
            }
            for (Http2Stream s : streams.values()) {
                s.sendWindow += delta;
            }
            initialSendWindow = value;
            windowOpened.signalAll();
        } finally {
            windowLock.unlock();
        }
    }

    private void onPing(int flags, int id, int length) throws IOException, Http2Exception {
        if (length != 8) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "PING length " + length);
        }
        if (id != 0) {
            throw error(Http2Exception.PROTOCOL_ERROR, "PING on a stream");
        }
        unproductive();
        if ((flags & Http2.FLAG_ACK) == 0) {
            long data = 0;
            for (int i = 0; i < 8; i++) {
                data = (data << 8) | (payload[i] & 0xff);
            }
            frames.ping(true, data);
        }
    }

    private boolean onGoAway(int id, int length) throws Http2Exception {
        if (id != 0) {
            throw error(Http2Exception.PROTOCOL_ERROR, "GOAWAY on a stream");
        }
        if (length < 8) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "GOAWAY length " + length);
        }
        peerGoingAway = true;
        return inUse.get() > 0;
    }

    private void onWindowUpdate(int id, int length) throws IOException, Http2Exception {
        if (length != 4) {
            throw error(Http2Exception.FRAME_SIZE_ERROR, "WINDOW_UPDATE length " + length);
        }
        int inc =
                ((payload[0] & 0x7f) << 24)
                        | ((payload[1] & 0xff) << 16)
                        | ((payload[2] & 0xff) << 8)
                        | (payload[3] & 0xff);
        if (id == 0) {
            if (inc == 0) {
                throw error(Http2Exception.PROTOCOL_ERROR, "Zero window increment");
            }
            windowLock.lock();
            try {
                if (sendWindow + inc > Http2.MAX_WINDOW) {
                    throw error(Http2Exception.FLOW_CONTROL_ERROR, "Connection window overflow");
                }
                sendWindow += inc;
                windowOpened.signalAll();
            } finally {
                windowLock.unlock();
            }
            return;
        }
        if (id > lastStreamId) {
            throw error(Http2Exception.PROTOCOL_ERROR, "WINDOW_UPDATE on idle stream " + id);
        }
        Http2Stream s = streams.get(id);
        if (s == null) {
            return;
        }
        if (inc == 0) {
            reset(s, Http2Exception.PROTOCOL_ERROR);
            return;
        }
        boolean overflow;
        windowLock.lock();
        try {
            overflow = s.sendWindow + inc > Http2.MAX_WINDOW;
            if (!overflow) {
                s.sendWindow += inc;
                windowOpened.signalAll();
            }
        } finally {
            windowLock.unlock();
        }
        if (overflow) {
            reset(s, Http2Exception.FLOW_CONTROL_ERROR);
        }
    }

    /**
     * Takes up to {@code want} bytes of send window for {@code s}, waiting at most the stream idle
     * timeout for a WINDOW_UPDATE; on timeout the stream is reset with CANCEL.
     */
    int reserve(Http2Stream s, int want) throws IOException {
        long nanos = config.streamIdleTimeout().toNanos();
        windowLock.lock();
        try {
            while (true) {
                if (closed) {
                    throw new IOException("Connection closed");
                }
                if (s.reset) {
                    throw new IOException("Stream reset");
                }
                long n =
                        Math.min(
                                Math.min(want, Http2.FRAME_SIZE),
                                Math.min(s.sendWindow, sendWindow));
                if (n > 0) {
                    s.sendWindow -= n;
                    sendWindow -= n;
                    return (int) n;
                }
                if (nanos <= 0) {
                    s.reset = true;
                    break;
                }
                nanos = windowOpened.awaitNanos(nanos);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting for flow-control window");
        } finally {
            windowLock.unlock();
        }
        rst(s.id, Http2Exception.CANCEL);
        streams.remove(s.id, s);
        throw new IOException("Flow-control window stalled");
    }

    /** Marks {@code s} reset so its writer stops; never interrupts the handler. */
    void markReset(Http2Stream s) {
        windowLock.lock();
        try {
            s.reset = true;
            windowOpened.signalAll();
        } finally {
            windowLock.unlock();
        }
    }

    private void unproductive() throws Http2Exception {
        long now = System.nanoTime();
        if (now - unproductiveStart > SECOND) {
            unproductiveStart = now;
            unproductive = 0;
        }
        if (++unproductive > Http2.MAX_UNPRODUCTIVE_PER_SECOND) {
            throw error(Http2Exception.ENHANCE_YOUR_CALM, "Too many unproductive frames");
        }
    }

    private void teardown() {
        windowLock.lock();
        try {
            closed = true;
            windowOpened.signalAll();
        } finally {
            windowLock.unlock();
        }
        closeSocket();
        for (Http2Stream s : streams.values()) {
            if (!s.dispatched) {
                end(s);
            }
        }
        for (Http2Stream s : running) {
            s.interrupt();
        }
        try {
            slots.acquire(Http2.MAX_STREAMS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeSocket() {
        try {
            socket.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Close failed", e);
        }
    }

    private void readFully(byte[] b, int len) throws IOException {
        if (in.readNBytes(b, 0, len) < len) {
            throw new EOFException("Connection closed mid-frame");
        }
    }

    private static Http2Exception error(int code, String message) {
        return new Http2Exception(code, message);
    }
}
