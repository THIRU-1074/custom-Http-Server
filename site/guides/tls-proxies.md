# TLS and proxies

Jolt can serve HTTPS itself, but most production setups put a reverse proxy or a platform load balancer in front and terminate TLS there. This page covers both, and how Jolt learns the real client address and scheme when a proxy is in the way.

## Serving HTTPS directly

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import java.nio.file.Path;

public class Main {
    public static void main(String[] args) {
        char[] password = System.getenv("KEYSTORE_PASSWORD").toCharArray();
        JoltConfig config = JoltConfig.defaults()
                .tls(Path.of("keystore.p12"), password)
                .secureCookies(true);

        App app = Jolt.create(config);
        app.get("/hello", (req, res) -> res.text("hi over " + req.scheme()));
        app.listen(8443).closeOnShutdown();
    }
}
```

`JoltConfig.tls(Path keystore, char[] password)` loads a PKCS12 keystore containing the private key and certificate chain. It throws `IllegalArgumentException` if the keystore cannot be loaded with that password. If you build your own `SSLContext` (for example to reload certificates), use `tls(SSLContext)`.

What you get:

- TLS 1.2 and 1.3 only.
- Only forward-secret AEAD cipher suites: all TLS 1.3 suites, and TLS 1.2 suites that use ECDHE or DHE with AES-GCM or ChaCha20.
- `req.scheme()` returns `https`, so `SecurityHeaders.hsts(...)` predicates like `req -> req.scheme().equals("https")` work.

!!! note
    TLS is off by default. Cookies still need `secureCookies(true)` to carry the `Secure` flag; Jolt does not infer it from TLS.

When the server is at its connection limit on a TLS port, new connections are closed without an HTTP response (plain HTTP ports answer `503`).

### A development keystore

```bash
keytool -genkeypair -alias jolt -keyalg RSA -keysize 2048 \
  -dname "CN=localhost" -ext "san=dns:localhost,ip:127.0.0.1" \
  -validity 365 -storetype PKCS12 \
  -keystore keystore.p12 -storepass changeit
```

```bash
KEYSTORE_PASSWORD=changeit java -jar app.jar
curl -k https://localhost:8443/hello     # -k skips verification of the self-signed certificate
```

This self-signed keystore is for development only. In production use a certificate from a real CA, keep the keystore out of version control, and read the password from the environment or a secret store.

## Behind a reverse proxy

A proxy such as nginx, Caddy, Traefik or a cloud load balancer terminates TLS and forwards plain HTTP to Jolt on a private address. Jolt then sees the proxy as the TCP peer. Without extra configuration, `req.remoteAddress()` is the proxy's address, `req.scheme()` is `http` and `req.host()` is the `Host` header.

To use the original values, tell Jolt which peers to trust with `trustProxy`:

```java
JoltConfig config = JoltConfig.fromEnv()
        .trustProxy("10.0.0.0/8", "127.0.0.1", "::1");   // addresses or CIDR blocks
App app = Jolt.create(config);
```

When, and only when, the TCP peer matches an entry:

| Header | Effect |
| --- | --- |
| `X-Forwarded-For` | `req.remoteAddress()` becomes the rightmost entry that is not itself a trusted proxy |
| `X-Forwarded-Proto` | `req.scheme()` becomes `http` or `https` (other values are ignored) |
| `X-Forwarded-Host` | `req.host()` becomes the forwarded host (invalid values are ignored) |

If the `X-Forwarded-For` header contains something that is not an IP address, Jolt ignores it and keeps the peer address. The default is to trust nobody. An entry that is not an IP literal or a valid CIDR block makes `trustProxy` throw `IllegalArgumentException`.

!!! warning "Trust only your own proxy"
    If you trust a range that clients can connect from directly, any client can forge `X-Forwarded-For` and bypass `RateLimit.perIp` and any IP-based rule. Bind Jolt to a private interface or firewall the port so only the proxy can reach it.

Once the proxy is trusted, the rest follows: `RateLimit.perIp` keys on the real client, and `SecurityHeaders` can send HSTS because `req.scheme()` is `https`.

```java
app.use(SecurityHeaders.defaults()
        .hsts(java.time.Duration.ofDays(365), req -> req.scheme().equals("https")));
app.use(RateLimit.perIp(100, java.time.Duration.ofMinutes(1)));
```

### nginx example

```text
server {
    listen 443 ssl;
    server_name app.example.com;
    # ssl_certificate and ssl_certificate_key here

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_read_timeout 120s;
    }

    # WebSockets
    location /ws/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_read_timeout 1h;
    }
}
```

With this setup use `trustProxy("127.0.0.1")`. `res.sse()` already sends `X-Accel-Buffering: no`, so nginx does not buffer event streams.

!!! tip "Origin checks and the Host header"
    CSRF and WebSocket origin checks compare `Origin` with the request host. Make sure the proxy forwards the public `Host` (or `X-Forwarded-Host` from a trusted proxy), otherwise legitimate browser requests fail the check.

## Timeouts and proxy idle timeouts

Several timers interact. Keep them in this order.

| Timer | Where | Default |
| --- | --- | --- |
| Read timeout | Jolt `readTimeout` | 10 s to receive a request; slow clients get `408` |
| Keep-alive timeout | Jolt `keepAliveTimeout` | 5 s between requests on a connection |
| Requests per connection | Jolt `maxRequestsPerConnection` | 100 |
| Stream idle / max | Jolt `streamTimeouts(idle, max)` | 60 s / 1 hour |
| Proxy idle timeout | nginx, load balancer, platform | commonly 30 to 120 s |

- **Plain requests.** If Jolt closes an idle keep-alive connection while the proxy is about to reuse it, the proxy sees a reset and may return `502`. Set `keepAliveTimeout` longer than the proxy's idle timeout for upstream connections, for example `JoltConfig.defaults().keepAliveTimeout(Duration.ofSeconds(75))` behind a load balancer with a 60 s timeout.
- **Streams.** A proxy closes any connection with no traffic for its idle timeout, including a quiet SSE stream. Send keep-alives more often than both the proxy's idle timeout and Jolt's stream `idle` timeout. `Hub.sse` sends one every 15 seconds; write your own with `EventStream.comment("")` otherwise. `streamTimeouts(idle, max)` needs a positive `idle`; `Duration.ZERO` for `max` means no cap on total age. See [Streaming](streaming.md).
- **Slow upstreams.** Jolt handlers run on virtual threads, so a long handler holds a connection, not an OS thread. Make sure the proxy's read timeout is longer than your slowest response.

## Testing it

`JoltTest` can set the TCP peer to simulate a proxy:

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class ProxyTest {
    @Test
    void honoursForwardedHeadersOnlyFromTrustedPeers() {
        App app = Jolt.create(JoltConfig.defaults().trustProxy("10.0.0.0/8"));
        app.get("/", (req, res) -> res.text(req.remoteAddress() + "|" + req.scheme()));

        JoltTest t = JoltTest.of(app);
        t.get("/").remoteAddress("10.1.2.3")
                .header("X-Forwarded-For", "203.0.113.9")
                .header("X-Forwarded-Proto", "https")
                .expect(200).body("203.0.113.9|https");
        t.get("/").remoteAddress("8.8.8.8")
                .header("X-Forwarded-For", "203.0.113.9")
                .expect(200).body("8.8.8.8|http");
    }
}
```

## See also

- [Security defaults](security.md)
- [Streaming, SSE and WebSockets](streaming.md)
- [Deployment](deployment.md)
