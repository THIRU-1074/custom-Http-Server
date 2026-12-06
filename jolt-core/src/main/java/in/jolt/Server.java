package in.jolt;

import in.jolt.internal.http.ConnectionHandler;
import in.jolt.internal.http.Metrics;
import in.jolt.internal.http.Poller;
import in.jolt.internal.http.Tls;
import in.jolt.internal.http.TrustedProxies;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.ServerSocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLServerSocket;

/**
 * A running server. One virtual thread serves each connection, bounded by {@code maxConnections}.
 * At the limit, the longest-idle keep-alive connection is closed to admit a new one; a new
 * connection is refused with 503 only when every connection has a request in flight.
 */
public final class Server implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger("in.jolt");
    private static final long GRACE_SECONDS = 5;
    private static final long ACCEPT_BACKOFF_MS = 50;

    private final JoltConfig config;
    private final ConnectionHandler.Dispatcher dispatcher;
    private final TrustedProxies trusted;
    private final ServerSocket serverSocket;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits;
    private final Poller poller;
    private final Set<ConnectionHandler> live = ConcurrentHashMap.newKeySet();
    private final Thread acceptor;
    private final Object closeLock = new Object();
    private volatile boolean closing;
    private boolean closed;
    private final List<Hook> hooks;
    private Thread shutdownHook;

    private static ServerSocket bind(JoltConfig config, int port) throws IOException {
        InetAddress address = InetAddress.getByName(config.bindAddress());
        if (config.tls() == null) {
            ServerSocketChannel channel = ServerSocketChannel.open();
            try {
                channel.bind(new InetSocketAddress(address, port), 1024);
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
            return channel.socket();
        }
        var socket =
                (SSLServerSocket)
                        config.tls()
                                .getServerSocketFactory()
                                .createServerSocket(port, 1024, address);
        Tls.harden(socket);
        if (config.http2()) {
            Tls.offerH2(socket);
        }
        return socket;
    }

    /** TLS sockets have no channel to select on, so their idle time stays on their own thread. */
    private static Poller openPoller(JoltConfig config, Executor executor) {
        if (config.tls() != null) {
            return null;
        }
        try {
            return new Poller(executor, config.keepAliveTimeout());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Connections the keep-alive poller is holding between requests. */
    int parkedConnections() {
        return (int) live.stream().filter(ConnectionHandler::parked).count();
    }

    /** A lifecycle entry; any side may be {@code null}. */
    record Hook(Runnable start, Runnable draining, Runnable stop) {
        Hook(Runnable start, Runnable stop) {
            this(start, null, stop);
        }
    }

    static List<Hook> startHooks(List<Hook> hooks) {
        int done = 0;
        try {
            for (; done < hooks.size(); done++) {
                Runnable start = hooks.get(done).start();
                if (start != null) {
                    start.run();
                }
            }
            return List.copyOf(hooks);
        } catch (Throwable t) {
            stopHooksUnchecked(rollbackHooks(hooks, done));
            if (t instanceof Error e) {
                throw e;
            }
            throw new IllegalStateException("onStart hook failed, listen aborted", t);
        }
    }

    static void stopHooks(List<Hook> hooks) {
        Error drainError = drainHooksUnchecked(hooks);
        Error stopError = stopHooksUnchecked(hooks);
        Error first = drainError != null ? drainError : stopError;
        if (first != null) {
            throw first;
        }
    }

    private static List<Hook> rollbackHooks(List<Hook> hooks, int started) {
        List<Hook> rollback = new ArrayList<>();
        for (int i = 0; i < hooks.size(); i++) {
            Hook h = hooks.get(i);
            if (h.stop() != null && (h.start() == null || i < started)) {
                rollback.add(h);
            }
        }
        return rollback;
    }

    static Error drainHooksUnchecked(List<Hook> hooks) {
        List<Runnable> drains = new ArrayList<>();
        for (Hook h : hooks) {
            if (h.draining() != null) {
                drains.add(h.draining());
            }
        }
        return runReverseHooks(drains, "onDraining");
    }

    private static Error stopHooksUnchecked(List<Hook> hooks) {
        List<Runnable> stops = new ArrayList<>();
        for (Hook h : hooks) {
            if (h.stop() != null) {
                stops.add(h.stop());
            }
        }
        return runReverseHooks(stops, "onStop");
    }

    static Server start(
            JoltConfig config, int port, ConnectionHandler.Dispatcher dispatcher, List<Hook> hooks)
            throws IOException {
        List<Hook> started = startHooks(hooks);
        ServerSocket socket = null;
        try {
            socket = bind(config, port);
            return new Server(config, socket, dispatcher, started);
        } catch (Throwable t) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // closing after a failed start; the original failure is the one to report
                }
            }
            stopHooksUnchecked(started);
            throw t;
        }
    }

    Server(JoltConfig config, ServerSocket serverSocket, ConnectionHandler.Dispatcher dispatcher) {
        this(config, serverSocket, dispatcher, List.<Hook>of());
    }

    private Server(
            JoltConfig config,
            ServerSocket serverSocket,
            ConnectionHandler.Dispatcher dispatcher,
            List<Hook> hooks) {
        this.hooks = hooks;
        this.config = config;
        this.dispatcher = dispatcher;
        this.trusted = TrustedProxies.from(config);
        this.permits = new Semaphore(config.maxConnections());
        this.serverSocket = serverSocket;
        this.poller = openPoller(config, executor);
        this.acceptor = new Thread(this::acceptLoop, "jolt-acceptor");
        acceptor.start();
    }

    /** The bound port, useful after {@code listen(0)}. */
    public int port() {
        return serverSocket.getLocalPort();
    }

    /** Closes this server from a JVM shutdown hook. Calling it again has no effect. */
    public synchronized Server closeOnShutdown() {
        if (shutdownHook == null && !closing) {
            shutdownHook = new Thread(this::shutdown, "jolt-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        }
        return this;
    }

    synchronized Thread shutdownHook() {
        return shutdownHook;
    }

    private synchronized void unregisterHook() {
        if (shutdownHook != null && Thread.currentThread() != shutdownHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down
            }
            shutdownHook = null;
        }
    }

    private void acceptLoop() {
        while (!closing) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (closing || serverSocket.isClosed()) {
                    return;
                }
                LOG.log(System.Logger.Level.WARNING, "Accept failed, retrying", e);
                try {
                    Thread.sleep(ACCEPT_BACKOFF_MS);
                } catch (InterruptedException ie) {
                    return;
                }
                continue;
            }
            if (!permits.tryAcquire() && !reclaimIdle()) {
                ConnectionHandler.reject(socket, config);
                continue;
            }
            var handler =
                    new ConnectionHandler(
                            socket,
                            config,
                            dispatcher,
                            () -> closing,
                            trusted,
                            poller,
                            this::release,
                            executor);
            live.add(handler);
            Metrics opened = dispatcher.metrics();
            if (opened != null) {
                opened.connectionOpened();
            }
            try {
                executor.execute(handler);
            } catch (RuntimeException e) {
                handler.closeIfIdle();
            }
        }
    }

    /**
     * At the connection limit, closes the connection that has waited longest for its next request
     * and takes its permit. False when every connection has a request in flight.
     */
    private boolean reclaimIdle() {
        ConnectionHandler oldest = null;
        long since = 0;
        for (ConnectionHandler h : live) {
            OptionalLong s = h.idleSince();
            if (s.isPresent() && (oldest == null || s.getAsLong() - since < 0)) {
                oldest = h;
                since = s.getAsLong();
            }
        }
        if (oldest == null) {
            return false;
        }
        oldest.closeIfIdle();
        return permits.tryAcquire();
    }

    private void release(ConnectionHandler handler) {
        live.remove(handler);
        permits.release();
        Metrics m = dispatcher.metrics();
        if (m != null) {
            m.connectionClosed();
        }
    }

    /**
     * Stops accepting, lets in-flight requests finish (up to 5 s), then drops what is left. Safe to
     * call more than once and from several threads: the first caller drains, the others wait for it
     * to finish.
     */
    @Override
    public void close() {
        if (shutdown() instanceof Error e) {
            throw e;
        }
    }

    private Error shutdown() {
        synchronized (closeLock) {
            if (closed) {
                return null;
            }
            closing = true;
            unregisterHook();
            Error drainError = null;
            try {
                serverSocket.close();
                acceptor.join();
                if (poller != null) {
                    poller.close();
                }
                live.forEach(ConnectionHandler::closeIfIdle);
                drainError = drainHooksUnchecked(hooks);
                executor.shutdown();
                if (!executor.awaitTermination(GRACE_SECONDS, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (IOException e) {
                LOG.log(System.Logger.Level.WARNING, "Closing server socket failed", e);
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            } finally {
                closed = true;
            }
            Error stopError = stopHooksUnchecked(hooks);
            return drainError != null ? drainError : stopError;
        }
    }

    private static Error runReverseHooks(List<Runnable> list, String label) {
        Error first = null;
        for (int i = list.size() - 1; i >= 0; i--) {
            try {
                list.get(i).run();
            } catch (Throwable t) {
                LOG.log(System.Logger.Level.WARNING, label + " hook failed", t);
                if (first == null && t instanceof Error e) {
                    first = e;
                }
            }
        }
        return first;
    }
}
