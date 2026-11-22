package io.github.hrutishaa.smarthttp.pktline;

import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PktLineTest {
    @Test
    void examplesFromGitProtocolCommon() {
        assertEncoded("0006a\n", "a\n");
        assertEncoded("0005a", "a");
        assertEncoded("000bfoobar\n", "foobar\n");
        PktLineWriter flush = new PktLineWriter();
        flush.flush();
        assertArrayEquals("0000".getBytes(StandardCharsets.US_ASCII), flush.toByteArray());
        PktLineWriter delim = new PktLineWriter();
        delim.delim();
        delim.responseEnd();
        assertArrayEquals("00010002".getBytes(StandardCharsets.US_ASCII), delim.toByteArray());
    }

    @Test
    void roundTripTextAndBinary() {
        byte[] payload = new byte[] {0, 1, 2, (byte) 0xff, '\n'};
        PktLineWriter writer = new PktLineWriter();
        writer.data(payload);
        writer.line("NAK");
        writer.flush();
        List<Packet> packets = PktLineReader.decodeAll(writer.toByteArray());
        assertEquals(3, packets.size());
        assertArrayEquals(payload, ((Packet.Data) packets.get(0)).payload());
        assertEquals("NAK", PktLineReader.text((Packet.Data) packets.get(1)));
        assertInstanceOf(Packet.Flush.class, packets.get(2));
    }

    @Test
    void rejectsLengthOutsideTheSpec() {
        assertThrows(ProtocolException.class, () -> PktLineReader.decodeAll("0003".getBytes(StandardCharsets.US_ASCII)));
        assertThrows(ProtocolException.class, () -> PktLineReader.decodeAll("zzzz".getBytes(StandardCharsets.US_ASCII)));
        assertThrows(ProtocolException.class, () -> PktLineReader.decodeAll("0006a".getBytes(StandardCharsets.US_ASCII)));
        PktLineWriter writer = new PktLineWriter();
        assertThrows(ProtocolException.class, () -> writer.data(new byte[65517]));
    }

    @Test
    void serviceLineMatchesTheHttpSpec() {
        PktLineWriter writer = new PktLineWriter();
        writer.line("# service=git-upload-pack");
        assertTrue(new String(writer.toByteArray(), StandardCharsets.US_ASCII).startsWith("001e# service=git-upload-pack\n"));
        PktLineWriter receive = new PktLineWriter();
        receive.line("# service=git-receive-pack");
        assertTrue(new String(receive.toByteArray(), StandardCharsets.US_ASCII).startsWith("001f# service=git-receive-pack\n"));
    }

    private static void assertEncoded(String onTheWire, String payload) {
        List<Packet> packets = PktLineReader.decodeAll(onTheWire.getBytes(StandardCharsets.US_ASCII));
        assertEquals(1, packets.size());
        assertArrayEquals(payload.getBytes(StandardCharsets.US_ASCII), ((Packet.Data) packets.get(0)).payload());
    }
}
