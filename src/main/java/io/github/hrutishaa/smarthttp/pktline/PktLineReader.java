package io.github.hrutishaa.smarthttp.pktline;

import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import io.github.hrutishaa.smarthttp.util.Hex;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads pkt-lines. A pkt-len counts itself: {@code 0006a\n} is the payload {@code a\n}.
 * Maximum data packet is 65520 bytes (4 byte length + 65516 payload).
 */
public final class PktLineReader implements AutoCloseable {
    public static final int MAX_PACKET = 65520;

    private final InputStream in;

    public PktLineReader(InputStream in) {
        this.in = in;
    }

    public static List<Packet> decodeAll(byte[] data) {
        try (PktLineReader reader = new PktLineReader(new ByteArrayInputStream(data))) {
            List<Packet> packets = new ArrayList<>();
            while (true) {
                Packet packet = reader.readOrNull();
                if (packet == null) {
                    return packets;
                }
                packets.add(packet);
            }
        } catch (IOException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    /** @return the next packet, or {@code null} at a clean EOF before a length header */
    public Packet readOrNull() throws IOException {
        byte[] len = readHeaderOrEof();
        if (len == null) {
            return null;
        }
        int n;
        try {
            n = Hex.parse4(len);
        } catch (IllegalArgumentException e) {
            throw new ProtocolException("invalid pkt-len");
        }
        if (n == 0) {
            return new Packet.Flush();
        }
        if (n == 1) {
            return new Packet.Delim();
        }
        if (n == 2) {
            return new Packet.ResponseEnd();
        }
        if (n < 4 || n > MAX_PACKET) {
            throw new ProtocolException("pkt-len " + n + " is outside 4.." + MAX_PACKET);
        }
        return new Packet.Data(readFully(n - 4));
    }

    public Packet readRequired() throws IOException {
        Packet packet = readOrNull();
        if (packet == null) {
            throw new EOFException("unexpected EOF in pkt-line stream");
        }
        return packet;
    }

    /** Data and delimiter packets up to, but not including, the flush that ends the section. */
    public List<Packet> readUntilFlush() throws IOException {
        List<Packet> packets = new ArrayList<>();
        while (true) {
            Packet packet = readRequired();
            if (packet instanceof Packet.Flush) {
                return packets;
            }
            packets.add(packet);
        }
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    private byte[] readHeaderOrEof() throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        byte[] len = new byte[4];
        len[0] = (byte) first;
        int got = 1;
        while (got < 4) {
            int n = in.read(len, got, 4 - got);
            if (n < 0) {
                throw new ProtocolException("truncated pkt-len");
            }
            got += n;
        }
        return len;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r < 0) {
                throw new ProtocolException("truncated pkt-line payload");
            }
            got += r;
        }
        return buf;
    }

    /** Drops one trailing LF. Git senders SHOULD include it; receivers must accept either. */
    public static String text(byte[] payload) {
        int len = payload.length;
        if (len > 0 && payload[len - 1] == '\n') {
            len--;
        }
        return new String(payload, 0, len, StandardCharsets.UTF_8);
    }

    public static String text(Packet.Data data) {
        return text(data.payload());
    }
}
