package io.github.hrutishaa.smarthttp.pack;

import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import io.github.hrutishaa.smarthttp.util.Zlib;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PackTest {
    @Test
    void roundTripWholeObjects() {
        GitObject blob = new GitObject("blob", "hello smart http\n".getBytes(StandardCharsets.UTF_8));
        GitObject tree = new GitObject("tree", new byte[0]);
        byte[] pack = PackWriter.write(List.of(tree, blob));
        List<GitObject> read = PackReader.read(pack, id -> Optional.empty());
        assertEquals(2, read.size());
        assertEquals(blob.id(), read.stream().filter(object -> object.type().equals("blob")).findFirst().orElseThrow().id());
        assertEquals(tree.id(), read.stream().filter(object -> object.type().equals("tree")).findFirst().orElseThrow().id());
    }

    @Test
    void checksumMismatchIsRejected() {
        byte[] pack = PackWriter.write(List.of(new GitObject("blob", "x".getBytes(StandardCharsets.UTF_8))));
        pack[pack.length - 1] ^= 0x01;
        assertThrows(ProtocolException.class, () -> PackReader.read(pack, id -> Optional.empty()));
    }

    @Test
    void copyAndInsertDelta() {
        byte[] base = "Hello world".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        delta.writeBytes(Delta.encodeSize(base.length));
        byte[] target = "Hello git".getBytes(StandardCharsets.UTF_8);
        delta.writeBytes(Delta.encodeSize(target.length));
        int command = 0x80 | 0x01 | 0x10;
        delta.write(command);
        delta.write(0);
        delta.write(6);
        delta.write(3);
        delta.writeBytes("git".getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(target, Delta.apply(base, delta.toByteArray()));
    }

    @Test
    void refDeltaAndOfsDeltaResolveInsideThePack() throws Exception {
        GitObject base = new GitObject("blob", "Hello world".getBytes(StandardCharsets.UTF_8));
        byte[] rebuilt = Delta.apply(base.content(), literalDelta(base.content(), "Hello git".getBytes(StandardCharsets.UTF_8)));
        assertEquals("Hello git", new String(rebuilt, StandardCharsets.UTF_8));

        byte[] refPack = packWithRefDelta(base, "Hello git".getBytes(StandardCharsets.UTF_8));
        List<GitObject> fromRef = PackReader.read(refPack, id -> Optional.empty());
        assertEquals(List.of(base.id().hex(), GitObjectId(rebuilt)),
                fromRef.stream().map(object -> object.id().hex()).sorted().toList());

        byte[] ofsPack = packWithOfsDelta(base, "Hello git".getBytes(StandardCharsets.UTF_8));
        List<GitObject> fromOfs = PackReader.read(ofsPack, id -> Optional.empty());
        assertEquals(2, fromOfs.size());
        assertTrueContent(fromOfs, "Hello git");
    }

    @Test
    void thinRefDeltaUsesTheObjectStore() {
        GitObject base = new GitObject("blob", "base-bytes".getBytes(StandardCharsets.UTF_8));
        byte[] pack = packWithOnlyRefDelta(base.id(), literalDelta(base.content(), "base-bytes!".getBytes(StandardCharsets.UTF_8)),
                "base-bytes!".getBytes(StandardCharsets.UTF_8).length);
        List<GitObject> objects = PackReader.read(pack, id -> id.equals(base.id()) ? Optional.of(base) : Optional.empty());
        assertEquals(1, objects.size());
        assertEquals("base-bytes!", new String(objects.get(0).content(), StandardCharsets.UTF_8));
    }

    private static void assertTrueContent(List<GitObject> objects, String text) {
        assertTrue(objects.stream().anyMatch(object -> text.equals(new String(object.content(), StandardCharsets.UTF_8))));
    }

    private static boolean assertTrue(boolean value) {
        org.junit.jupiter.api.Assertions.assertTrue(value);
        return value;
    }

    private static String GitObjectId(byte[] content) {
        return new GitObject("blob", content).id().hex();
    }

    private static byte[] literalDelta(byte[] base, byte[] target) {
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        delta.writeBytes(Delta.encodeSize(base.length));
        delta.writeBytes(Delta.encodeSize(target.length));
        int offset = 0;
        while (offset < target.length) {
            int n = Math.min(127, target.length - offset);
            delta.write(n);
            delta.write(target, offset, n);
            offset += n;
        }
        return delta.toByteArray();
    }

    private static byte[] packWithRefDelta(GitObject base, byte[] target) throws Exception {
        byte[] delta = literalDelta(base.content(), target);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {'P', 'A', 'C', 'K'});
        writeInt(body, 2);
        writeInt(body, 2);
        PackWriter.writeHeader(body, PackWriter.typeCode("blob"), base.content().length);
        body.writeBytes(Zlib.compress(base.content()));
        PackWriter.writeHeader(body, 7, delta.length);
        body.writeBytes(base.id().bytes());
        body.writeBytes(Zlib.compress(delta));
        return finish(body);
    }

    private static byte[] packWithOfsDelta(GitObject base, byte[] target) throws Exception {
        byte[] delta = literalDelta(base.content(), target);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {'P', 'A', 'C', 'K'});
        writeInt(body, 2);
        writeInt(body, 2);
        PackWriter.writeHeader(body, PackWriter.typeCode("blob"), base.content().length);
        byte[] compressedBase = Zlib.compress(base.content());
        body.writeBytes(compressedBase);
        int header = body.size();
        PackWriter.writeHeader(body, 6, delta.length);
        int distance = header - 12;
        writeOfs(body, distance);
        body.writeBytes(Zlib.compress(delta));
        return finish(body);
    }

    private static byte[] packWithOnlyRefDelta(ObjectId base, byte[] delta, int ignored) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {'P', 'A', 'C', 'K'});
        writeInt(body, 2);
        writeInt(body, 1);
        PackWriter.writeHeader(body, 7, delta.length);
        body.writeBytes(base.bytes());
        body.writeBytes(Zlib.compress(delta));
        return finish(body);
    }

    private static byte[] finish(ByteArrayOutputStream body) {
        try {
            byte[] unsigned = body.toByteArray();
            byte[] checksum = MessageDigest.getInstance("SHA-1").digest(unsigned);
            byte[] pack = Arrays.copyOf(unsigned, unsigned.length + 20);
            System.arraycopy(checksum, 0, pack, unsigned.length, 20);
            return pack;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    /** Git's OFS_DELTA distance: keep adding one before shifting the next 7 bits. */
    private static void writeOfs(ByteArrayOutputStream out, int distance) {
        byte[] buf = new byte[10];
        int pos = buf.length - 1;
        buf[pos] = (byte) (distance & 0x7f);
        while ((distance >>>= 7) != 0) {
            distance--;
            buf[--pos] = (byte) (0x80 | (distance & 0x7f));
        }
        out.write(buf, pos, buf.length - pos);
    }
}
