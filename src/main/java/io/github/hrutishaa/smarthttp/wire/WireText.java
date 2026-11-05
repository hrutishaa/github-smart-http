package io.github.hrutishaa.smarthttp.wire;

import io.github.hrutishaa.smarthttp.util.Hex;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Renders a smart HTTP body as one pkt-line per row, then a PACK summary. */
public final class WireText {
    private WireText() {
    }

    public static String annotate(byte[] data) {
        StringBuilder text = new StringBuilder();
        int offset = 0;
        while (offset + 4 <= data.length) {
            if (isPack(data, offset)) {
                text.append(packSummary(data, offset));
                break;
            }
            int length;
            try {
                length = Hex.parse4(Arrays.copyOfRange(data, offset, offset + 4));
            } catch (RuntimeException e) {
                text.append("... binary ").append(data.length - offset).append(" bytes\n");
                break;
            }
            if (length == 0) {
                text.append("0000\n");
                offset += 4;
                continue;
            }
            if (length == 1) {
                text.append("0001\n");
                offset += 4;
                continue;
            }
            if (length == 2) {
                text.append("0002\n");
                offset += 4;
                continue;
            }
            if (length < 4 || offset + length > data.length) {
                text.append("... truncated pkt-line\n");
                break;
            }
            byte[] payload = Arrays.copyOfRange(data, offset + 4, offset + length);
            text.append(String.format("%04x", length));
            if (payload.length > 0 && payload[0] >= 1 && payload[0] <= 3) {
                text.append(" sideband ").append(payload[0] & 0xff).append(" (").append(payload.length - 1).append(" bytes)");
                if ((payload[0] & 0xff) == 1 && isPack(payload, 1)) {
                    text.append(" ").append(packSummary(payload, 1).stripTrailing());
                }
                text.append('\n');
            } else {
                String shown = new String(payload, StandardCharsets.UTF_8).replace("\0", "\\0");
                if (shown.endsWith("\n")) {
                    shown = shown.substring(0, shown.length() - 1);
                }
                text.append(shown).append('\n');
            }
            offset += length;
        }
        return text.toString();
    }

    private static boolean isPack(byte[] data, int offset) {
        return offset + 4 <= data.length
                && data[offset] == 'P'
                && data[offset + 1] == 'A'
                && data[offset + 2] == 'C'
                && data[offset + 3] == 'K';
    }

    private static String packSummary(byte[] data, int offset) {
        if (offset + 12 > data.length) {
            return "PACK (" + (data.length - offset) + " bytes)\n";
        }
        int version = readInt(data, offset + 4);
        int count = readInt(data, offset + 8);
        return "PACK version " + version + ", " + count + " objects, " + (data.length - offset) + " bytes\n";
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }
}
