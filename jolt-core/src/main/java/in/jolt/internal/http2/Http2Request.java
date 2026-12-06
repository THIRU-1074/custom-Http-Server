package in.jolt.internal.http2;

import in.jolt.HttpException;
import in.jolt.HttpStatus;
import in.jolt.JoltConfig;
import in.jolt.Request;
import in.jolt.internal.http.Codec;
import in.jolt.internal.http.TrustedProxies;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Turns a decoded HTTP/2 header list and body into a {@link Request}, enforcing RFC 9113 8.2-8.3.
 */
final class Http2Request {

    private static final Set<String> METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");
    private static final Set<String> CONNECTION_SPECIFIC =
            Set.of("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade");

    private Http2Request() {}

    /**
     * @throws Http2Exception PROTOCOL_ERROR for a malformed request, to reset the stream
     * @throws HttpException for a well-formed request the server refuses (400, 431, 501)
     */
    static Request toRequest(
            List<Map.Entry<String, String>> fields,
            byte[] body,
            String peer,
            boolean tls,
            TrustedProxies trusted,
            JoltConfig config)
            throws Http2Exception {
        String method = null;
        String scheme = null;
        String target = null;
        String authority = null;
        boolean regular = false;
        int count = 0;
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> f : fields) {
            String name = f.getKey();
            String value = f.getValue();
            checkValue(value);
            if (name.startsWith(":")) {
                if (regular) {
                    throw malformed("Pseudo-header after a regular field");
                }
                switch (name) {
                    case ":method" -> method = once(method, value, name);
                    case ":scheme" -> scheme = once(scheme, value, name);
                    case ":path" -> target = once(target, value, name);
                    case ":authority" -> authority = once(authority, value, name);
                    default -> throw malformed("Unknown pseudo-header " + name);
                }
                continue;
            }
            regular = true;
            checkName(name);
            if (CONNECTION_SPECIFIC.contains(name)) {
                throw malformed("Connection-specific field " + name);
            }
            if (name.equals("te") && !value.equalsIgnoreCase("trailers")) {
                throw malformed("TE other than trailers");
            }
            boolean splitCookie = name.equals("cookie") && headers.containsKey("cookie");
            if (!splitCookie && ++count > config.maxHeaderCount()) {
                throw new HttpException(HttpStatus.HEADER_FIELDS_TOO_LARGE, "Too many headers");
            }
            String sep = name.equals("cookie") ? "; " : ", ";
            headers.merge(name, value, (a, b) -> a + sep + b);
        }
        if (method == null) {
            throw malformed("Missing :method");
        }
        if (!METHODS.contains(method)) {
            throw new HttpException(HttpStatus.NOT_IMPLEMENTED, "Unsupported method " + method);
        }
        if (scheme == null || target == null || target.isEmpty()) {
            throw malformed("Missing :scheme or :path");
        }
        if (!target.startsWith("/")) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "Request target must start with '/'");
        }
        if (authority != null) {
            headers.put("host", authority);
        }
        int q = target.indexOf('?');
        String rawPath = q < 0 ? target : target.substring(0, q);
        String rawQuery = q < 0 ? "" : target.substring(q + 1);
        String path;
        try {
            path = Codec.percentDecode(rawPath, false);
        } catch (IllegalArgumentException e) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "Bad percent-encoding in path");
        }
        return trusted.request(config, method, path, rawQuery, headers, body, peer, tls, "HTTP/2");
    }

    /** The declared content-length, or -1 when absent. */
    static long contentLength(List<Map.Entry<String, String>> fields) throws Http2Exception {
        long length = -1;
        for (Map.Entry<String, String> f : fields) {
            if (!f.getKey().equals("content-length")) {
                continue;
            }
            String v = f.getValue();
            if (v.isEmpty() || v.length() > 18 || !v.chars().allMatch(c -> c >= '0' && c <= '9')) {
                throw malformed("Invalid content-length");
            }
            long n = Long.parseLong(v);
            if (length >= 0 && n != length) {
                throw malformed("Conflicting content-length");
            }
            length = n;
        }
        return length;
    }

    private static String once(String current, String value, String name) throws Http2Exception {
        if (current != null) {
            throw malformed("Repeated " + name);
        }
        return value;
    }

    private static void checkName(String name) throws Http2Exception {
        if (name.isEmpty()) {
            throw malformed("Empty field name");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7f || (c >= 'A' && c <= 'Z') || c == ':') {
                throw malformed("Invalid field name");
            }
        }
    }

    private static void checkValue(String value) throws Http2Exception {
        int n = value.length();
        for (int i = 0; i < n; i++) {
            char c = value.charAt(i);
            if (c < ' ' && c != '\t' || c == 0x7f) {
                throw malformed("Control character in field value");
            }
        }
        if (n > 0 && (isSpace(value.charAt(0)) || isSpace(value.charAt(n - 1)))) {
            throw malformed("Whitespace around field value");
        }
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t';
    }

    private static Http2Exception malformed(String message) {
        return new Http2Exception(Http2Exception.PROTOCOL_ERROR, message);
    }
}
