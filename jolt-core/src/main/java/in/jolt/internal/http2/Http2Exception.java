package in.jolt.internal.http2;

/**
 * An HTTP/2 error carrying an RFC 9113 section 7 error code. {@link #headerListTooLarge()} marks a
 * header block that decoded cleanly but exceeded the header list limit, so the stream can get 431.
 */
public final class Http2Exception extends Exception {

    private static final long serialVersionUID = 1L;

    public static final int NO_ERROR = 0x0;
    public static final int PROTOCOL_ERROR = 0x1;
    public static final int INTERNAL_ERROR = 0x2;
    public static final int FLOW_CONTROL_ERROR = 0x3;
    public static final int SETTINGS_TIMEOUT = 0x4;
    public static final int STREAM_CLOSED = 0x5;
    public static final int FRAME_SIZE_ERROR = 0x6;
    public static final int REFUSED_STREAM = 0x7;
    public static final int CANCEL = 0x8;
    public static final int COMPRESSION_ERROR = 0x9;
    public static final int CONNECT_ERROR = 0xa;
    public static final int ENHANCE_YOUR_CALM = 0xb;
    public static final int INADEQUATE_SECURITY = 0xc;
    public static final int HTTP_1_1_REQUIRED = 0xd;

    private final int errorCode;
    private final boolean headerListTooLarge;

    public Http2Exception(int errorCode, String message) {
        this(errorCode, message, false);
    }

    private Http2Exception(int errorCode, String message, boolean headerListTooLarge) {
        super(message);
        this.errorCode = errorCode;
        this.headerListTooLarge = headerListTooLarge;
    }

    /**
     * A stream-level error for a header list over the advertised limit. The HPACK state is intact,
     * so the caller should answer 431 rather than close the connection. Its code is
     * ENHANCE_YOUR_CALM.
     */
    public static Http2Exception tooLargeHeaderList(String message) {
        return new Http2Exception(ENHANCE_YOUR_CALM, message, true);
    }

    public int errorCode() {
        return errorCode;
    }

    public boolean headerListTooLarge() {
        return headerListTooLarge;
    }
}
