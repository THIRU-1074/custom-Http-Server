package in.jolt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TlsTest {

    private static final char[] PASSWORD = TestCerts.PASSWORD;

    static Path keystore;

    @BeforeAll
    static void generateKeystore() throws Exception {
        keystore = TestCerts.keystore();
    }

    private static SSLContext trusting() throws Exception {
        return TestCerts.trusting();
    }

    private static App app() {
        App app = Jolt.create(JoltConfig.defaults().tls(keystore, PASSWORD));
        app.get("/scheme", (req, res) -> res.text(req.scheme()));
        return app;
    }

    @Test
    void servesHttpsAndReportsTheScheme() throws Exception {
        HttpClient client = HttpClient.newBuilder().sslContext(trusting()).build();
        try (Server server = app().listen(0)) {
            HttpResponse<String> r =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "https://127.0.0.1:"
                                                            + server.port()
                                                            + "/scheme"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode());
            assertEquals("https", r.body());
            String protocol = r.sslSession().orElseThrow().getProtocol();
            assertTrue(protocol.equals("TLSv1.3") || protocol.equals("TLSv1.2"), protocol);
            String suite = r.sslSession().orElseThrow().getCipherSuite();
            assertTrue(suite.contains("GCM") || suite.contains("CHACHA20"), suite);
        }
    }

    @Test
    void oldProtocolsAreRefused() throws Exception {
        try (Server server = app().listen(0);
                SSLSocket s =
                        (SSLSocket)
                                trusting()
                                        .getSocketFactory()
                                        .createSocket("127.0.0.1", server.port())) {
            s.setSoTimeout(3000);
            s.setEnabledProtocols(new String[] {"TLSv1.1", "TLSv1"});
            assertThrows(IOException.class, s::startHandshake);
        }
    }

    @Test
    void plainHttpToATlsPortFailsFast() throws Exception {
        try (Server server = app().listen(0);
                java.net.Socket c = new java.net.Socket("127.0.0.1", server.port())) {
            c.setSoTimeout(3000);
            long start = System.nanoTime();
            c.getOutputStream().write("GET /scheme HTTP/1.1\r\nHost: t\r\n\r\n".getBytes());
            try {
                c.getInputStream().readAllBytes();
            } catch (IOException closed) {
                // reset by the server is as good as a clean close
            }
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2000);
        }
    }

    @Test
    void onlyForwardSecretAeadSuitesStayEnabled() throws Exception {
        try (javax.net.ssl.SSLServerSocket s =
                (javax.net.ssl.SSLServerSocket)
                        in.jolt.internal.http.Tls.context(keystore, PASSWORD)
                                .getServerSocketFactory()
                                .createServerSocket()) {
            s.setEnabledCipherSuites(s.getSupportedCipherSuites());
            in.jolt.internal.http.Tls.harden(s);
            String[] suites = s.getEnabledCipherSuites();
            assertTrue(suites.length > 0);
            for (String c : suites) {
                assertTrue(
                        c.startsWith("TLS_AES_")
                                || c.startsWith("TLS_CHACHA20_")
                                || (c.startsWith("TLS_ECDHE_") || c.startsWith("TLS_DHE_"))
                                        && (c.contains("_GCM_") || c.contains("CHACHA20")),
                        c);
                assertTrue(!c.startsWith("TLS_RSA_"), c);
            }
        }
    }

    @Test
    void suiteFilterKeepsOnlyForwardSecretAead() {
        assertTrue(in.jolt.internal.http.Tls.isAllowed("TLS_AES_256_GCM_SHA384"));
        assertTrue(in.jolt.internal.http.Tls.isAllowed("TLS_CHACHA20_POLY1305_SHA256"));
        assertTrue(in.jolt.internal.http.Tls.isAllowed("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"));
        assertTrue(
                in.jolt.internal.http.Tls.isAllowed(
                        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256"));
        assertTrue(in.jolt.internal.http.Tls.isAllowed("TLS_DHE_RSA_WITH_AES_256_GCM_SHA384"));
        assertTrue(!in.jolt.internal.http.Tls.isAllowed("TLS_RSA_WITH_AES_128_GCM_SHA256"));
        assertTrue(!in.jolt.internal.http.Tls.isAllowed("TLS_ECDH_RSA_WITH_AES_128_GCM_SHA256"));
        assertTrue(!in.jolt.internal.http.Tls.isAllowed("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA"));
    }

    @Test
    void rejectedTlsClientsDoNotBlockTheAcceptor() throws Exception {
        Duration readTimeout = Duration.ofSeconds(8);
        App app =
                Jolt.create(
                        JoltConfig.defaults()
                                .maxConnections(1)
                                .readTimeout(readTimeout)
                                .tls(keystore, PASSWORD));
        app.get("/scheme", (req, res) -> res.text(req.scheme()));
        HttpClient client = HttpClient.newBuilder().sslContext(trusting()).build();
        try (Server server = app.listen(0)) {
            java.net.Socket holder = new java.net.Socket("127.0.0.1", server.port());
            Thread.sleep(100);
            java.net.Socket silent = new java.net.Socket("127.0.0.1", server.port());
            Thread.sleep(100);
            holder.close();
            Thread.sleep(150);
            long start = System.nanoTime();
            HttpResponse<String> r =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "https://127.0.0.1:"
                                                            + server.port()
                                                            + "/scheme"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals("https", r.body());
            long elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(
                    elapsed < readTimeout.toMillis() / 2,
                    "request waited " + elapsed + " ms, as if blocked behind the silent client");
            silent.close();
        }
    }

    @Test
    void plainHttpStaysTheDefault() throws Exception {
        App app = Jolt.create();
        app.get("/scheme", (req, res) -> res.text(req.scheme()));
        try (Server server = app.listen(0);
                RawClient c = new RawClient(server.port())) {
            assertEquals("http", c.get("/scheme").text());
        }
    }

    @Test
    void badKeystorePasswordIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> JoltConfig.defaults().tls(keystore, "wrong".toCharArray()));
    }

    private static String negotiate(JoltConfig config) throws Exception {
        try (Server server = Jolt.create(config).listen(0);
                SSLSocket s =
                        (SSLSocket)
                                trusting()
                                        .getSocketFactory()
                                        .createSocket("127.0.0.1", server.port())) {
            s.setSoTimeout(3000);
            SSLParameters p = s.getSSLParameters();
            p.setApplicationProtocols(new String[] {"h2", "http/1.1"});
            s.setSSLParameters(p);
            s.startHandshake();
            return s.getApplicationProtocol();
        }
    }

    @Test
    void noAlpnUnlessHttp2IsEnabled() throws Exception {
        String off = negotiate(JoltConfig.defaults().tls(keystore, PASSWORD));
        assertTrue(off == null || off.isEmpty(), off);
        assertEquals("h2", negotiate(JoltConfig.defaults().tls(keystore, PASSWORD).http2(true)));
    }

    @Test
    void offeringH2KeepsTheHardenedProtocolsAndSuites() throws Exception {
        SSLContext ctx = in.jolt.internal.http.Tls.context(keystore, PASSWORD);
        try (SSLServerSocket plain =
                        (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
                SSLServerSocket h2 =
                        (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket()) {
            in.jolt.internal.http.Tls.harden(plain);
            in.jolt.internal.http.Tls.harden(h2);
            in.jolt.internal.http.Tls.offerH2(h2);
            assertArrayEquals(plain.getEnabledProtocols(), h2.getEnabledProtocols());
            assertArrayEquals(plain.getEnabledCipherSuites(), h2.getEnabledCipherSuites());
            assertArrayEquals(
                    new String[] {"h2", "http/1.1"},
                    h2.getSSLParameters().getApplicationProtocols());
        }
    }
}
