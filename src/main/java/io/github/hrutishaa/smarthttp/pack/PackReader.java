package io.github.hrutishaa.smarthttp.pack;

import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import io.github.hrutishaa.smarthttp.util.Zlib;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Reads a PACK version 2 stream, including thin packs whose REF_DELTA bases
 * already live in the repository. OFS_DELTA bases are earlier objects in the
 * same pack; the distance uses Git's "add one before shifting" encoding.
 */
public final class PackReader {
    public static final int MAX_OBJECTS = 100_000;
    public static final int MAX_OBJECT_BYTES = 16 * 1024 * 1024;

    private PackReader() {
    }

    public static List<GitObject> read(byte[] pack, Function<ObjectId, Optional<GitObject>> lookup) {
        if (pack.length < 32) {
            throw new ProtocolException("pack is shorter than a header and checksum");
        }
        byte[] expected = Arrays.copyOfRange(pack, pack.length - 20, pack.length);
        byte[] actual = sha1(pack, 0, pack.length - 20);
        if (!Arrays.equals(expected, actual)) {
            throw new ProtocolException("pack checksum mismatch");
        }
        if (pack[0] != 'P' || pack[1] != 'A' || pack[2] != 'C' || pack[3] != 'K') {
            throw new ProtocolException("pack is missing the PACK signature");
        }
        int version = readInt(pack, 4);
        if (version != 2) {
            throw new ProtocolException("unsupported pack version " + version + " (this build speaks version 2 / SHA-1)");
        }
        int count = readInt(pack, 8);
        if (count < 0 || count > MAX_OBJECTS) {
            throw new ProtocolException("unreasonable pack object count " + count);
        }
        List<Entry> entries = new ArrayList<>(count);
        int pos = 12;
        int end = pack.length - 20;
        for (int i = 0; i < count; i++) {
            int header = pos;
            int typeByte = pack[pos] & 0xff;
            int type = (typeByte >> 4) & 7;
            long size = typeByte & 0x0f;
            int shift = 4;
            while ((typeByte & 0x80) != 0) {
                pos++;
                if (pos >= end) {
                    throw new ProtocolException("truncated pack object header");
                }
                typeByte = pack[pos] & 0xff;
                size |= (long) (typeByte & 0x7f) << shift;
                shift += 7;
            }
            pos++;
            ObjectId baseId = null;
            Long baseOffset = null;
            if (type == 7) {
                if (pos + ObjectId.LENGTH > end) {
                    throw new ProtocolException("truncated REF_DELTA base");
                }
                baseId = ObjectId.of(Arrays.copyOfRange(pack, pos, pos + ObjectId.LENGTH));
                pos += ObjectId.LENGTH;
            } else if (type == 6) {
                if (pos >= end) {
                    throw new ProtocolException("truncated OFS_DELTA offset");
                }
                int c = pack[pos++] & 0xff;
                long distance = c & 0x7f;
                while ((c & 0x80) != 0) {
                    if (pos >= end) {
                        throw new ProtocolException("truncated OFS_DELTA offset");
                    }
                    c = pack[pos++] & 0xff;
                    distance = ((distance + 1) << 7) | (c & 0x7f);
                }
                baseOffset = header - distance;
            } else if (type < 1 || type > 4) {
                throw new ProtocolException("unsupported pack object type " + type);
            }
            if (size > MAX_OBJECT_BYTES) {
                throw new ProtocolException("pack object exceeds " + MAX_OBJECT_BYTES + " bytes");
            }
            Zlib.Inflated inflated = inflate(pack, pos, (int) size);
            if (inflated.data().length != size) {
                throw new ProtocolException("pack object inflated to " + inflated.data().length + ", header said " + size);
            }
            entries.add(new Entry(type, header, baseId, baseOffset, inflated.data()));
            pos = inflated.nextOffset();
        }
        if (pos != end) {
            throw new ProtocolException("pack ended at " + pos + " instead of " + end);
        }
        resolve(entries, lookup);
        List<GitObject> objects = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            objects.add(new GitObject(entry.resolvedType, entry.resolved));
        }
        return objects;
    }

    private static void resolve(List<Entry> entries, Function<ObjectId, Optional<GitObject>> lookup) {
        for (int guard = 0; guard <= entries.size(); guard++) {
            boolean pending = false;
            boolean progress = false;
            for (Entry entry : entries) {
                if (entry.resolved != null) {
                    continue;
                }
                pending = true;
                if (entry.type >= 1 && entry.type <= 4) {
                    entry.resolvedType = PackWriter.typeName(entry.type);
                    entry.resolved = entry.inflated;
                    progress = true;
                    continue;
                }
                GitObject base = baseOf(entry, entries, lookup);
                if (base == null) {
                    continue;
                }
                entry.resolved = Delta.apply(base.content(), entry.inflated);
                entry.resolvedType = base.type();
                progress = true;
            }
            if (!pending) {
                return;
            }
            if (!progress) {
                throw new ProtocolException("unresolved delta base");
            }
        }
        throw new ProtocolException("delta chain did not resolve");
    }

    private static GitObject baseOf(Entry entry, List<Entry> entries, Function<ObjectId, Optional<GitObject>> lookup) {
        if (entry.baseId != null) {
            for (Entry other : entries) {
                if (other.resolved != null && new GitObject(other.resolvedType, other.resolved).id().equals(entry.baseId)) {
                    return new GitObject(other.resolvedType, other.resolved);
                }
            }
            return lookup.apply(entry.baseId).orElse(null);
        }
        if (entry.baseOffset != null) {
            for (Entry other : entries) {
                if (other.header == entry.baseOffset) {
                    if (other.resolved == null) {
                        return null;
                    }
                    return new GitObject(other.resolvedType, other.resolved);
                }
            }
        }
        return null;
    }

    private static Zlib.Inflated inflate(byte[] pack, int offset, int expected) {
        try {
            return Zlib.inflate(pack, offset, MAX_OBJECT_BYTES);
        } catch (IllegalArgumentException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }

    private static byte[] sha1(byte[] data, int offset, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(data, offset, length);
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Entry {
        private final int type;
        private final int header;
        private final ObjectId baseId;
        private final Long baseOffset;
        private final byte[] inflated;
        private String resolvedType;
        private byte[] resolved;

        private Entry(int type, int header, ObjectId baseId, Long baseOffset, byte[] inflated) {
            this.type = type;
            this.header = header;
            this.baseId = baseId;
            this.baseOffset = baseOffset;
            this.inflated = inflated;
        }
    }
}
