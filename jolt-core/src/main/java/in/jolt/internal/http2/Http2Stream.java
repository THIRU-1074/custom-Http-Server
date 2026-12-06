package in.jolt.internal.http2;

import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.Reply;
import in.jolt.Request;
import in.jolt.Response;
import in.jolt.WebSocketHandler;
import in.jolt.internal.http.ConnectionHandler;
import in.jolt.internal.http.Live;
import in.jolt.internal.http.Metrics;
import in.jolt.internal.http.ResponseWriter;
import in.jolt.internal.http.StreamGuard;
import in.jolt.internal.http.StreamSink;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** One request/response exchange on an HTTP/2 connection. */
final class Http2Stream implements Live {

    private static final System.Logger LOG = System.getLogger("in.jolt");
    private static final byte[] EMPTY = new byte[0];
    private static final Set<String> HOP_BY_HOP =
            Set.of("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade");

    final int id;
    private final Http2Connection conn;
    final AtomicBoolean released = new AtomicBoolean();

    List<Map.Entry<String, String>> fields;
    ByteArrayOutputStream body;
    long declared = -1;
    long received;
    long heldBytes;
    int recvWindow = Http2.DEFAULT_WINDOW;
    int uncredited;
    long lastActive;
    boolean discarding;
    boolean dispatched;
    boolean head;
    volatile boolean endStreamReceived;

    long sendWindow;
    volatile boolean reset;

    private volatile boolean expired;
    private volatile Thread thread;
    private Sink sink;
    private boolean ended;
    private boolean failed;
    private String method;
    private int bodyIn;

    Http2Stream(Http2Connection conn, int id, long sendWindow) {
        this.conn = conn;
        this.id = id;
        this.sendWindow = sendWindow;
    }

    void markReset() {
        conn.markReset(this);
    }

    void interrupt() {
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
    }

    /** Runs the handler and sends what it produced; errors stay on this stream. */
    void dispatch(Request req) {
        thread = Thread.currentThread();
        method = req.method();
        bodyIn = req.body().length;
        ConnectionHandler.Dispatcher inner = conn.dispatcher;
        Metrics metrics = inner.metrics();
        long start = System.nanoTime();
        Response res =
                ConnectionHandler.respond(
                        new ConnectionHandler.Dispatcher() {
                            @Override
                            public void dispatch(Request r, Response out) throws Exception {
                                out.live(Http2Stream.this);
                                try {
                                    inner.dispatch(r, out);
                                } catch (Exception e) {
                                    if (!out.isStreaming()) {
                                        throw e;
                                    }
                                    failed(r, e);
                                }
                            }

                            @Override
                            public Reply<?> mapError(Throwable t, Request r) {
                                return inner.mapError(t, r);
                            }
                        },
                        conn.config,
                        req);
        try {
            if (sink != null) {
                if (metrics != null) {
                    metrics.streamEnded(false);
                }
                if (failed || !res.isStreaming()) {
                    sink.abort();
                } else {
                    sink.close();
                }
                return;
            }
            if (metrics != null) {
                metrics.record(
                        req.method(),
                        res.statusCode(),
                        System.nanoTime() - start,
                        bodyIn,
                        res.body().length);
            }
            Thread.interrupted();
            send(res);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "HTTP/2 stream " + id + " ended", e);
            abandon();
        }
    }

    /** Resets a stream whose final frames could not be written, so the client never waits. */
    private void abandon() {
        if (ended || reset) {
            return;
        }
        ended = true;
        try {
            conn.rst(id, expired ? Http2Exception.CANCEL : Http2Exception.INTERNAL_ERROR);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "RST_STREAM not sent", e);
        }
        markReset();
    }

    /** Sends an error decided before any handler ran, then stops a request still uploading. */
    void reply(Response res) {
        thread = Thread.currentThread();
        try {
            send(res);
            if (!endStreamReceived && !reset) {
                conn.rst(id, Http2Exception.NO_ERROR);
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "HTTP/2 stream " + id + " ended", e);
            abandon();
        }
    }

    private void failed(Request r, Exception e) {
        failed = true;
        if (e instanceof IOException) {
            LOG.log(System.Logger.Level.DEBUG, "Streaming stream ended", e);
        } else {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "Handler failed after streaming began on " + r.method() + " " + r.path(),
                    e);
        }
    }

    private void send(Response res) throws IOException {
        int status = res.statusCode();
        byte[] bytes = ResponseWriter.bodyless(status) ? EMPTY : res.body();
        boolean noData = head || bytes.length == 0;
        checkOpen();
        conn.frames.headers(
                id, fields(res, ResponseWriter.bodyless(status) ? -1 : bytes.length), noData);
        ended = noData;
        if (!noData) {
            write(bytes, true);
            ended = true;
        }
    }

    @Override
    public StreamSink open(Response res) throws IOException {
        if (sink != null) {
            throw new IllegalStateException("Stream already open");
        }
        checkOpen();
        Metrics metrics = conn.dispatcher.metrics();
        if (metrics != null) {
            metrics.streamStarted(false);
            metrics.recordStreamed(method, res.statusCode(), bodyIn);
        }
        StreamGuard guard =
                new StreamGuard(
                        this::expire,
                        conn.config.streamIdleTimeout(),
                        conn.config.streamMaxDuration());
        try {
            conn.frames.headers(id, fields(res, -1), head);
        } catch (IOException e) {
            guard.close();
            throw e;
        }
        ended = head;
        sink = new Sink(guard);
        return sink;
    }

    @Override
    public void upgrade(Request req, String accept, WebSocketHandler handler) {
        throw new HttpException(HttpStatus.NOT_IMPLEMENTED, "WebSocket needs HTTP/1.1");
    }

    private void expire() {
        expired = true;
        markReset();
    }

    private void checkOpen() throws IOException {
        if (reset) {
            throw new IOException("Stream reset");
        }
    }

    private void write(byte[] b, boolean end) throws IOException {
        int off = 0;
        int len = b.length;
        while (len > 0) {
            int n = conn.reserve(this, len);
            conn.frames.data(id, b, off, n, end && n == len);
            off += n;
            len -= n;
        }
    }

    private static List<Map.Entry<String, String>> fields(Response res, long contentLength) {
        List<Map.Entry<String, String>> out = new ArrayList<>();
        out.add(Map.entry(":status", Integer.toString(res.statusCode())));
        for (Map.Entry<String, String> h : ResponseWriter.fields(res)) {
            String name = h.getKey().toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(name)) {
                out.add(Map.entry(name, h.getValue()));
            }
        }
        if (contentLength >= 0) {
            out.add(Map.entry("content-length", Long.toString(contentLength)));
        }
        return out;
    }

    private final class Sink implements StreamSink {
        private final StreamGuard guard;

        Sink(StreamGuard guard) {
            this.guard = guard;
        }

        @Override
        public void write(byte[] data) throws IOException {
            if (head) {
                return;
            }
            checkOpen();
            guard.touch();
            Http2Stream.this.write(data, false);
            guard.touch();
        }

        @Override
        public void flush() {}

        @Override
        public void close() throws IOException {
            guard.close();
            if (ended) {
                return;
            }
            ended = true;
            if (expired) {
                conn.rst(id, Http2Exception.CANCEL);
            } else if (!reset) {
                conn.frames.endStream(id);
            }
        }

        @Override
        public void abort() {
            guard.close();
            if (ended) {
                return;
            }
            ended = true;
            try {
                if (expired) {
                    conn.rst(id, Http2Exception.CANCEL);
                } else if (!reset) {
                    conn.rst(id, Http2Exception.INTERNAL_ERROR);
                }
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "RST_STREAM not sent", e);
            }
            markReset();
        }
    }
}
