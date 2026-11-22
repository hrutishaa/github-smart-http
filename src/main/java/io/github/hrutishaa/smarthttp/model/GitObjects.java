package io.github.hrutishaa.smarthttp.model;

import io.github.hrutishaa.smarthttp.protocol.ProtocolException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Hashing and parsing for the object types a fetch or push has to walk. */
public final class GitObjects {
    private GitObjects() {
    }

    public static ObjectId id(String type, byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update((type + " " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
            digest.update(content);
            return ObjectId.of(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] formatTree(List<TreeEntry> entries) {
        List<TreeEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(TreeEntry::sortKey, Arrays::compareUnsigned));
        String previous = null;
        for (TreeEntry entry : sorted) {
            if (entry.name().equals(previous)) {
                throw new ProtocolException("duplicate tree entry " + entry.name());
            }
            previous = entry.name();
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (TreeEntry entry : sorted) {
            out.writeBytes(entry.mode().getBytes(StandardCharsets.US_ASCII));
            out.write(' ');
            out.writeBytes(entry.name().getBytes(StandardCharsets.UTF_8));
            out.write(0);
            out.writeBytes(entry.id().bytes());
        }
        return out.toByteArray();
    }

    public static List<TreeEntry> parseTree(byte[] content) {
        List<TreeEntry> entries = new ArrayList<>();
        int i = 0;
        while (i < content.length) {
            int space = indexOf(content, (byte) ' ', i);
            if (space < 0) {
                throw new ProtocolException("truncated tree entry");
            }
            String mode = new String(content, i, space - i, StandardCharsets.US_ASCII);
            int nul = indexOf(content, (byte) 0, space + 1);
            if (nul < 0 || nul + 1 + ObjectId.LENGTH > content.length) {
                throw new ProtocolException("truncated tree entry");
            }
            String name = new String(content, space + 1, nul - space - 1, StandardCharsets.UTF_8);
            byte[] raw = Arrays.copyOfRange(content, nul + 1, nul + 1 + ObjectId.LENGTH);
            entries.add(new TreeEntry(mode, name, ObjectId.of(raw)));
            i = nul + 1 + ObjectId.LENGTH;
        }
        return entries;
    }

    public static byte[] formatCommit(ObjectId tree, List<ObjectId> parents, Signature author, Signature committer, String message) {
        StringBuilder text = new StringBuilder();
        text.append("tree ").append(tree.hex()).append('\n');
        for (ObjectId parent : parents) {
            text.append("parent ").append(parent.hex()).append('\n');
        }
        text.append("author ").append(author.format()).append('\n');
        text.append("committer ").append(committer.format()).append('\n');
        text.append('\n');
        text.append(message);
        if (!message.endsWith("\n")) {
            text.append('\n');
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static CommitData parseCommit(byte[] content) {
        String text = new String(content, StandardCharsets.UTF_8);
        int split = text.indexOf("\n\n");
        String header = split < 0 ? text : text.substring(0, split);
        String message = split < 0 ? "" : text.substring(split + 2);
        ObjectId tree = null;
        List<ObjectId> parents = new ArrayList<>();
        String author = "";
        String committer = "";
        for (String line : header.split("\n", -1)) {
            if (line.startsWith(" ")) {
                continue;
            }
            if (line.startsWith("tree ")) {
                tree = ObjectId.parse(line.substring(5).trim());
            } else if (line.startsWith("parent ")) {
                parents.add(ObjectId.parse(line.substring(7).trim()));
            } else if (line.startsWith("author ")) {
                author = line.substring(7);
            } else if (line.startsWith("committer ")) {
                committer = line.substring(10);
            }
        }
        if (tree == null) {
            throw new ProtocolException("commit is missing a tree line");
        }
        return new CommitData(tree, parents, author, committer, message);
    }

    /** First {@code object} line of a tag, if this content is a tag object. */
    public static java.util.Optional<ObjectId> tagTarget(byte[] content) {
        String text = new String(content, StandardCharsets.UTF_8);
        for (String line : text.split("\n", -1)) {
            if (line.isEmpty()) {
                break;
            }
            if (line.startsWith("object ")) {
                return java.util.Optional.of(ObjectId.parse(line.substring(7).trim()));
            }
        }
        return java.util.Optional.empty();
    }

    private static int indexOf(byte[] data, byte needle, int from) {
        for (int i = from; i < data.length; i++) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }
}
