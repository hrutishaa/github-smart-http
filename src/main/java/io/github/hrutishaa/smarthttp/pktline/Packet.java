package io.github.hrutishaa.smarthttp.pktline;

import java.util.Arrays;

/**
 * One pkt-line. Lengths 0000, 0001 and 0002 are framing, not payloads.
 * See gitprotocol-common.
 */
public sealed interface Packet {
    /** Flush packet {@code 0000}. Ends an advertisement, a command list, or a side-band stream. */
    record Flush() implements Packet {
    }

    /** Delimiter packet {@code 0001}. Separates sections in protocol v2. */
    record Delim() implements Packet {
    }

    /** Response-end packet {@code 0002}. Marks the end of a stateless v2 response. */
    record ResponseEnd() implements Packet {
    }

    /** A data packet. The payload length is {@code pkt-len - 4} and may contain a trailing LF. */
    record Data(byte[] payload) implements Packet {
        public Data {
            payload = Arrays.copyOf(payload, payload.length);
        }

        @Override
        public byte[] payload() {
            return Arrays.copyOf(payload, payload.length);
        }
    }
}
