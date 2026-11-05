package io.github.hrutishaa.smarthttp.pack;

import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.util.Zlib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * PACK version 2 with whole objects only. Real {@code git push} often sends
 * OFS_DELTA and REF_DELTA; {@link PackReader} accepts those. This writer stays
 * thick and non-delta so a capture is easy to read and any Git client can fetch it.
 */
public final class PackWriter {
    private PackWriter() {
    }

    public static byte[] write(Collection<GitObject> objects) {
        List<GitObject> ordered = new ArrayList<>(objects);
        ordered.sort(Comparator.comparing(object -> object.id().hex()));
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[] {'P', 'A', 'C', 'K'});
        writeInt(body, 2);
        writeInt(body, ordered.size());
        for (GitObject object : ordered) {
            writeHeader(body, typeCode(object.type()), object.content().length);
            body.writeBytes(Zlib.compress(object.content()));
        }
        byte[] unsigned = body.toByteArray();
        byte[] checksum = sha1(unsigned);
        byte[] pack = new byte[unsigned.length + checksum.length];
        System.arraycopy(unsigned, 0, pack, 0, unsigned.length);
        System.arraycopy(checksum, 0, pack, unsigned.length, checksum.length);
        return pack;
    }

    public static int typeCode(String type) {
        return switch (type) {
            case "commit" -> 1;
            case "tree" -> 2;
            case "blob" -> 3;
            case "tag" -> 4;
            default -> throw new IllegalArgumentException("cannot pack type " + type);
        };
    }

    public static String typeName(int code) {
        return switch (code) {
            case 1 -> "commit";
            case 2 -> "tree";
            case 3 -> "blob";
            case 4 -> "tag";
            case 6 -> "ofs-delta";
            case 7 -> "ref-delta";
            default -> throw new IllegalArgumentException("unknown pack type " + code);
        };
    }

    static void writeHeader(ByteArrayOutputStream out, int type, long size) {
        int current = (int) (size & 0x0f) | (type << 4);
        size >>>= 4;
        while (size != 0) {
            out.write(current | 0x80);
            current = (int) (size & 0x7f);
            size >>>= 7;
        }
        out.write(current);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    private static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
