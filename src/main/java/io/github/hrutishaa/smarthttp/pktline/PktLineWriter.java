package io.github.hrutishaa.smarthttp.pktline;

import io.github.hrutishaa.smarthttp.protocol.ProtocolException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Writes pkt-lines and, after a flush, optional raw bytes such as a packfile. */
public final class PktLineWriter {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    public void data(byte[] payload) {
        if (payload.length > PktLineReader.MAX_PACKET - 4) {
            throw new ProtocolException("pkt-line payload exceeds 65516 bytes");
        }
        writeLength(payload.length + 4);
        out.write(payload, 0, payload.length);
    }

    /** UTF-8 text plus the LF Git includes in text pkt-lines. */
    public void line(String text) {
        if (text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0) {
            throw new ProtocolException("pkt-line text contains NUL or LF");
        }
        data((text + "\n").getBytes(StandardCharsets.UTF_8));
    }

    public void flush() {
        out.writeBytes("0000".getBytes(StandardCharsets.US_ASCII));
    }

    public void delim() {
        out.writeBytes("0001".getBytes(StandardCharsets.US_ASCII));
    }

    public void responseEnd() {
        out.writeBytes("0002".getBytes(StandardCharsets.US_ASCII));
    }

    /** Bytes that are not wrapped in a pkt-line. Used for the raw pack on receive-pack. */
    public void raw(byte[] bytes) {
        out.writeBytes(bytes);
    }

    public byte[] toByteArray() {
        return out.toByteArray();
    }

    public static byte[] error(String message) {
        PktLineWriter writer = new PktLineWriter();
        String flat = message.replace('\n', ' ').replace('\0', ' ');
        writer.line("ERR " + flat);
        return writer.toByteArray();
    }

    private void writeLength(int length) {
        String hex = String.format(Locale.ROOT, "%04x", length);
        out.writeBytes(hex.getBytes(StandardCharsets.US_ASCII));
    }
}
