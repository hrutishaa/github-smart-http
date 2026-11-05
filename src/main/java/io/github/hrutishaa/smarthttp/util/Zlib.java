package io.github.hrutishaa.smarthttp.util;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** zlib (RFC 1950) as used by loose objects and packfiles, not raw deflate. */
public final class Zlib {
    private Zlib() {
    }

    public static byte[] compress(byte[] input) {
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, input.length / 2));
            byte[] buf = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n == 0 && !deflater.finished()) {
                    throw new IllegalStateException("deflate made no progress");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    public static byte[] inflateFully(byte[] zlibBytes) {
        Inflated inflated = inflate(zlibBytes, 0, Integer.MAX_VALUE);
        if (inflated.nextOffset() != zlibBytes.length) {
            throw new IllegalArgumentException("trailing bytes after zlib stream");
        }
        return inflated.data();
    }

    /** Inflates one zlib member starting at {@code offset}. */
    public static Inflated inflate(byte[] source, int offset, int maxOutput) {
        if (offset < 0 || offset > source.length) {
            throw new IllegalArgumentException("bad zlib offset");
        }
        Inflater inflater = new Inflater();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            // Feed a window at a time. A packfile places the next object immediately
            // after this zlib member, and Inflater.getRemaining() tells us how much
            // of the last window was not part of the member.
            int pos = offset;
            while (!inflater.finished()) {
                if (inflater.needsInput()) {
                    if (pos >= source.length) {
                        throw new IllegalArgumentException("truncated zlib stream");
                    }
                    int n = Math.min(4096, source.length - pos);
                    inflater.setInput(source, pos, n);
                    pos += n;
                }
                int produced;
                try {
                    produced = inflater.inflate(buf);
                } catch (DataFormatException e) {
                    throw new IllegalArgumentException("zlib data: " + e.getMessage(), e);
                }
                if (produced == 0) {
                    if (inflater.finished()) {
                        break;
                    }
                    if (inflater.needsDictionary()) {
                        throw new IllegalArgumentException("zlib preset dictionary is not used by git");
                    }
                    if (inflater.needsInput()) {
                        continue;
                    }
                    throw new IllegalArgumentException("zlib inflate stalled");
                }
                if (out.size() + produced > maxOutput) {
                    throw new IllegalArgumentException("inflated object exceeds " + maxOutput + " bytes");
                }
                out.write(buf, 0, produced);
            }
            int next = pos - inflater.getRemaining();
            return new Inflated(out.toByteArray(), next);
        } finally {
            inflater.end();
        }
    }

    public record Inflated(byte[] data, int nextOffset) {
        public Inflated {
            data = Arrays.copyOf(data, data.length);
        }

        @Override
        public byte[] data() {
            return Arrays.copyOf(data, data.length);
        }
    }
}
