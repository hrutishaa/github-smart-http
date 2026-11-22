package io.github.hrutishaa.smarthttp.pack;

import io.github.hrutishaa.smarthttp.protocol.ProtocolException;

import java.io.ByteArrayOutputStream;

/**
 * Git pack delta instructions (gitformat-pack). A copy command replays bytes from the
 * base; an insert command appends literal bytes. The result replaces the base content
 * and keeps the base object's type.
 */
public final class Delta {
    private Delta() {
    }

    public static byte[] apply(byte[] base, byte[] delta) {
        Cursor cursor = new Cursor(delta);
        long sourceSize = cursor.readSize();
        long targetSize = cursor.readSize();
        if (sourceSize != base.length) {
            throw new ProtocolException("delta base size " + sourceSize + " does not match " + base.length);
        }
        if (targetSize > Integer.MAX_VALUE) {
            throw new ProtocolException("delta target is too large");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) targetSize);
        while (cursor.remaining() > 0) {
            int command = cursor.readByte();
            if ((command & 0x80) != 0) {
                long offset = 0;
                long size = 0;
                if ((command & 0x01) != 0) {
                    offset |= cursor.readByte();
                }
                if ((command & 0x02) != 0) {
                    offset |= (long) cursor.readByte() << 8;
                }
                if ((command & 0x04) != 0) {
                    offset |= (long) cursor.readByte() << 16;
                }
                if ((command & 0x08) != 0) {
                    offset |= (long) cursor.readByte() << 24;
                }
                if ((command & 0x10) != 0) {
                    size |= cursor.readByte();
                }
                if ((command & 0x20) != 0) {
                    size |= (long) cursor.readByte() << 8;
                }
                if ((command & 0x40) != 0) {
                    size |= (long) cursor.readByte() << 16;
                }
                if (size == 0) {
                    size = 0x10000;
                }
                if (offset < 0 || offset > base.length || size > base.length - offset) {
                    throw new ProtocolException("delta copy exceeds base");
                }
                out.writeBytes(java.util.Arrays.copyOfRange(base, (int) offset, (int) (offset + size)));
            } else if (command != 0) {
                out.writeBytes(cursor.readBytes(command));
            } else {
                throw new ProtocolException("invalid delta opcode 0");
            }
        }
        byte[] result = out.toByteArray();
        if (result.length != targetSize) {
            throw new ProtocolException("delta produced " + result.length + " bytes, header said " + targetSize);
        }
        return result;
    }

    /** Size encoding used inside a delta (7-bit groups, not the pack object header). */
    public static byte[] encodeSize(long size) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            int b = (int) (size & 0x7f);
            size >>>= 7;
            if (size != 0) {
                b |= 0x80;
            }
            out.write(b);
            if (size == 0) {
                return out.toByteArray();
            }
        }
    }

    private static final class Cursor {
        private final byte[] data;
        private int pos;

        private Cursor(byte[] data) {
            this.data = data;
        }

        private int remaining() {
            return data.length - pos;
        }

        private int readByte() {
            if (pos >= data.length) {
                throw new ProtocolException("truncated delta");
            }
            return data[pos++] & 0xff;
        }

        private byte[] readBytes(int n) {
            if (n < 0 || pos + n > data.length) {
                throw new ProtocolException("truncated delta");
            }
            byte[] slice = java.util.Arrays.copyOfRange(data, pos, pos + n);
            pos += n;
            return slice;
        }

        private long readSize() {
            long value = 0;
            int shift = 0;
            int b;
            do {
                b = readByte();
                value |= (long) (b & 0x7f) << shift;
                shift += 7;
                if (shift > 63) {
                    throw new ProtocolException("delta size overflow");
                }
            } while ((b & 0x80) != 0);
            return value;
        }
    }
}
