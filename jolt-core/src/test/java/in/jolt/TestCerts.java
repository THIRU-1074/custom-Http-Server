package in.jolt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** A self-signed localhost keystore generated once per test run, and a client that trusts it. */
final class TestCerts {

    static final char[] PASSWORD = "changeit".toCharArray();

    private static Path keystore;

    private TestCerts() {}

    static synchronized Path keystore() throws IOException, InterruptedException {
        if (keystore != null) {
            return keystore;
        }
        Path dir = Files.createTempDirectory("jolt-tls");
        Path file = dir.resolve("test.p12");
        String keytool =
                Path.of(System.getProperty("java.home"), "bin", "keytool")
                        .toAbsolutePath()
                        .toString();
        Process p =
                new ProcessBuilder(
                                keytool,
                                "-genkeypair",
                                "-alias",
                                "jolt",
                                "-keyalg",
                                "RSA",
                                "-keysize",
                                "2048",
                                "-dname",
                                "CN=localhost",
                                "-ext",
                                "san=dns:localhost,ip:127.0.0.1",
                                "-validity",
                                "2",
                                "-storetype",
                                "PKCS12",
                                "-keystore",
                                file.toString(),
                                "-storepass",
                                new String(PASSWORD))
                        .redirectErrorStream(true)
                        .start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) {
            throw new IOException("keytool failed");
        }
        file.toFile().deleteOnExit();
        dir.toFile().deleteOnExit();
        keystore = file;
        return file;
    }

    static SSLContext trustAll() throws Exception {
        TrustManager all =
                new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] c, String a) {}

                    public void checkServerTrusted(X509Certificate[] c, String a) {}

                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[] {all}, null);
        return ctx;
    }
}
