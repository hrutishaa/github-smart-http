package io.github.hrutishaa.smarthttp.util;

/** Lowercase hex, the encoding Git uses for object ids and pkt-line lengths. */
public final class Hex {
    private static final char[] DIGITS = "0123456789abcdef".toCharArray();

    private Hex() {
    }

    public static String encode(byte[] data) {
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xff;
            out[i * 2] = DIGITS[v >>> 4];
            out[i * 2 + 1] = DIGITS[v & 0x0f];
        }
        return new String(out);
    }

    public static byte[] decode(String hex) {
        if ((hex.length() & 1) != 0) {
            throw new IllegalArgumentException("hex length must be even");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("invalid hex");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    public static int parse4(byte[] ascii) {
        if (ascii.length != 4) {
            throw new IllegalArgumentException("pkt-len is 4 bytes");
        }
        int value = 0;
        for (byte b : ascii) {
            int d = Character.digit((char) (b & 0xff), 16);
            if (d < 0) {
                throw new IllegalArgumentException("non-hex pkt-len");
            }
            value = (value << 4) | d;
        }
        return value;
    }
}
