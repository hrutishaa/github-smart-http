package io.github.hrutishaa.smarthttp.model;

import java.util.Arrays;

/** A loose Git object: {@code <type> <size>\0<content>}, addressed by SHA-1 of those bytes. */
public final class GitObject {
    private final String type;
    private final byte[] content;
    private final ObjectId id;

    public GitObject(String type, byte[] content) {
        if (type == null || type.isBlank() || type.indexOf(' ') >= 0) {
            throw new IllegalArgumentException("invalid object type");
        }
        this.type = type;
        this.content = content.clone();
        this.id = GitObjects.id(type, this.content);
    }

    public String type() {
        return type;
    }

    public byte[] content() {
        return content.clone();
    }

    public ObjectId id() {
        return id;
    }

    public byte[] looseEncoded() {
        byte[] header = (type + " " + content.length + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] out = new byte[header.length + content.length];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(content, 0, out, header.length, content.length);
        return out;
    }
}
