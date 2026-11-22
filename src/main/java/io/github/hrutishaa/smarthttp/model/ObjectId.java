package io.github.hrutishaa.smarthttp.model;

import io.github.hrutishaa.smarthttp.util.Hex;

import java.util.Arrays;

/** SHA-1 object name. Git's smart HTTP still negotiates SHA-1 unless {@code object-format} says otherwise. */
public final class ObjectId {
    public static final int LENGTH = 20;
    public static final ObjectId ZERO = new ObjectId(new byte[LENGTH]);

    private final byte[] bytes;
    private final int hash;
    private String hex;

    private ObjectId(byte[] bytes) {
        if (bytes.length != LENGTH) {
            throw new IllegalArgumentException("object id must be 20 bytes");
        }
        this.bytes = bytes.clone();
        this.hash = Arrays.hashCode(this.bytes);
    }

    public static ObjectId of(byte[] bytes) {
        return new ObjectId(bytes);
    }

    public static ObjectId parse(String hex) {
        if (hex.length() != LENGTH * 2) {
            throw new IllegalArgumentException("object id must be 40 hex characters");
        }
        return new ObjectId(Hex.decode(hex));
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String hex() {
        if (hex == null) {
            hex = Hex.encode(bytes);
        }
        return hex;
    }

    public boolean isZero() {
        return Arrays.equals(bytes, ZERO.bytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ObjectId id && Arrays.equals(bytes, id.bytes);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        return hex();
    }
}
