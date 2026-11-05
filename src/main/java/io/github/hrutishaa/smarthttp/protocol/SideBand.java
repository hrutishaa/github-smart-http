package io.github.hrutishaa.smarthttp.protocol;

import io.github.hrutishaa.smarthttp.pktline.Packet;
import io.github.hrutishaa.smarthttp.pktline.PktLineReader;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Multiplexing on top of pkt-line. Byte 1 is pack data, byte 2 is progress,
 * byte 3 is a fatal error. side-band-64k allows 65515 data bytes so the whole
 * pkt-line stays within the 65520 byte maximum (4 byte length + 1 band + data).
 */
public final class SideBand {
    public static final byte PACK = 1;
    public static final byte PROGRESS = 2;
    public static final byte ERROR = 3;
    public static final int MAX_64K_DATA = 65515;
    public static final int MAX_SMALL_DATA = 999;

    private SideBand() {
    }

    public static void write(PktLineWriter out, byte[] pack, String progress, int maxData) {
        if (progress != null && !progress.isEmpty()) {
            writeBand(out, PROGRESS, progress.getBytes(StandardCharsets.UTF_8), maxData);
        }
        writeBand(out, PACK, pack, maxData);
        out.flush();
    }

    public static Demuxed readUntilFlush(PktLineReader reader) {
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        List<String> progress = new ArrayList<>();
        while (true) {
            Packet packet;
            try {
                packet = reader.readRequired();
            } catch (java.io.IOException e) {
                throw new ProtocolException(e.getMessage(), e);
            }
            if (packet instanceof Packet.Flush) {
                return new Demuxed(pack.toByteArray(), List.copyOf(progress));
            }
            if (!(packet instanceof Packet.Data data)) {
                throw new ProtocolException("side-band stream contained a framing packet");
            }
            byte[] payload = data.payload();
            if (payload.length == 0) {
                throw new ProtocolException("empty side-band packet");
            }
            int band = payload[0] & 0xff;
            byte[] rest = java.util.Arrays.copyOfRange(payload, 1, payload.length);
            switch (band) {
                case PACK -> pack.writeBytes(rest);
                case PROGRESS -> progress.add(new String(rest, StandardCharsets.UTF_8));
                case ERROR -> throw new ProtocolException(new String(rest, StandardCharsets.UTF_8).trim());
                default -> throw new ProtocolException("unknown side-band " + band);
            }
        }
    }

    private static void writeBand(PktLineWriter out, byte band, byte[] data, int maxData) {
        if (maxData < 1) {
            throw new ProtocolException("side-band chunk must be positive");
        }
        int offset = 0;
        do {
            int n = Math.min(maxData, data.length - offset);
            byte[] payload = new byte[1 + n];
            payload[0] = band;
            if (n > 0) {
                System.arraycopy(data, offset, payload, 1, n);
            }
            out.data(payload);
            offset += n;
        } while (offset < data.length);
    }

    public record Demuxed(byte[] pack, List<String> progress) {
    }
}
