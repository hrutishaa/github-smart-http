package io.github.hrutishaa.smarthttp.model;

/** One tree row: ASCII mode, a single path component, and a raw object id. */
public record TreeEntry(String mode, String name, ObjectId id) {
    public TreeEntry {
        if (mode == null || mode.isBlank() || name == null || name.isEmpty()) {
            throw new IllegalArgumentException("tree entry needs a mode and a name");
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("tree name must be a single component: " + name);
        }
    }

    public boolean isTree() {
        int bits = Integer.parseInt(mode, 8);
        return (bits & 0170000) == 0040000;
    }

    /** Git sorts a tree name as if a directory carried a trailing slash. */
    public byte[] sortKey() {
        byte[] raw = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (!isTree()) {
            return raw;
        }
        byte[] key = ArraysCopy(raw);
        return key;
    }

    private static byte[] ArraysCopy(byte[] raw) {
        byte[] key = new byte[raw.length + 1];
        System.arraycopy(raw, 0, key, 0, raw.length);
        key[raw.length] = '/';
        return key;
    }
}
