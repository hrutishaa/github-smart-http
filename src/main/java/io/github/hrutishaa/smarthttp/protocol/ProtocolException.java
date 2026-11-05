package io.github.hrutishaa.smarthttp.protocol;

/** A pkt-line or pack that does not follow the public Git protocol. */
public class ProtocolException extends RuntimeException {
    public ProtocolException(String message) {
        super(message);
    }

    public ProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
