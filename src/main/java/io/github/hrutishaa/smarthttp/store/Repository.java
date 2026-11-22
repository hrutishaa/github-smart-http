package io.github.hrutishaa.smarthttp.store;

import io.github.hrutishaa.smarthttp.model.CommitData;
import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.GitObjects;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.model.RefName;
import io.github.hrutishaa.smarthttp.model.Signature;
import io.github.hrutishaa.smarthttp.model.TreeEntry;
import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import io.github.hrutishaa.smarthttp.util.Zlib;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Minimal content-addressed store. Smart HTTP never moves a working tree;
 * it discovers these refs and ships the missing objects as a pack.
 * Objects are zlib-compressed loose files in the ordinary Git layout so
 * {@code git cat-file} can read them. Refs stay loose; packed-refs is not read.
 */
public final class Repository {
    private final Path gitDir;

    private Repository(Path gitDir) {
        this.gitDir = gitDir;
    }

    public static Repository init(Path gitDir) throws IOException {
        if (Files.exists(gitDir.resolve("HEAD"))) {
            throw new IOException("repository already exists: " + gitDir);
        }
        Files.createDirectories(gitDir.resolve("objects"));
        Files.createDirectories(gitDir.resolve("refs/heads"));
        Files.createDirectories(gitDir.resolve("refs/tags"));
        Files.writeString(gitDir.resolve("HEAD"), "ref: refs/heads/main\n");
        Files.writeString(gitDir.resolve("config"), """
                [core]
                \trepositoryformatversion = 0
                \tfilemode = true
                \tbare = true
                """);
        return new Repository(gitDir);
    }

    public static Repository open(Path gitDir) throws IOException {
        if (!Files.isRegularFile(gitDir.resolve("HEAD")) || !Files.isDirectory(gitDir.resolve("objects"))) {
            throw new IOException("not a git repository: " + gitDir);
        }
        return new Repository(gitDir);
    }

    public Path gitDir() {
        return gitDir;
    }

    public synchronized ObjectId put(String type, byte[] content) throws IOException {
        GitObject object = new GitObject(type, content);
        Path path = objectPath(object.id());
        if (Files.exists(path)) {
            return object.id();
        }
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
        Files.write(tmp, Zlib.compress(object.looseEncoded()));
        Files.move(tmp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return object.id();
    }

    public synchronized Optional<GitObject> read(ObjectId id) throws IOException {
        Path path = objectPath(id);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        byte[] raw;
        try {
            raw = Zlib.inflateFully(Files.readAllBytes(path));
        } catch (IllegalArgumentException e) {
            throw new IOException("corrupt object " + id.hex(), e);
        }
        int nul = indexOf(raw, (byte) 0);
        if (nul < 0) {
            throw new IOException("corrupt object header " + id.hex());
        }
        String header = new String(raw, 0, nul, StandardCharsets.US_ASCII);
        int space = header.indexOf(' ');
        if (space <= 0) {
            throw new IOException("corrupt object header " + id.hex());
        }
        String type = header.substring(0, space);
        int size = Integer.parseInt(header.substring(space + 1));
        byte[] content = java.util.Arrays.copyOfRange(raw, nul + 1, raw.length);
        if (content.length != size) {
            throw new IOException("object size mismatch for " + id.hex());
        }
        GitObject object = new GitObject(type, content);
        if (!object.id().equals(id)) {
            throw new IOException("object id mismatch for " + id.hex());
        }
        return Optional.of(object);
    }

    public synchronized boolean contains(ObjectId id) {
        return Files.isRegularFile(objectPath(id));
    }

    public synchronized void updateRef(String name, ObjectId id) throws IOException {
        RefName.check(name);
        Path file = refPath(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, id.hex() + "\n");
    }

    public synchronized void deleteRef(String name) throws IOException {
        RefName.check(name);
        Files.deleteIfExists(refPath(name));
    }

    public synchronized Optional<ObjectId> resolveRef(String name) throws IOException {
        if ("HEAD".equals(name)) {
            Head head = readHead();
            return Optional.ofNullable(head.target());
        }
        Path file = refPath(name);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        String text = Files.readString(file).trim();
        if (text.startsWith("ref: ")) {
            return resolveRef(text.substring(5).trim());
        }
        if (text.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ObjectId.parse(text));
    }

    public synchronized Head readHead() throws IOException {
        String text = Files.readString(gitDir.resolve("HEAD")).trim();
        if (text.startsWith("ref: ")) {
            String symbolic = text.substring(5).trim();
            return new Head(symbolic, resolveRef(symbolic).orElse(null));
        }
        return new Head(null, ObjectId.parse(text));
    }

    public synchronized void setSymbolicHead(String ref) throws IOException {
        RefName.check(ref);
        Files.writeString(gitDir.resolve("HEAD"), "ref: " + ref + "\n");
    }

    /** Loose refs under {@code refs/}, sorted by name. Does not include HEAD. */
    public synchronized Map<String, ObjectId> listRefs() throws IOException {
        Map<String, ObjectId> refs = new LinkedHashMap<>();
        Path refsDir = gitDir.resolve("refs");
        if (!Files.isDirectory(refsDir)) {
            return refs;
        }
        try (Stream<Path> walk = Files.walk(refsDir)) {
            List<Path> files = walk.filter(Files::isRegularFile)
                    .filter(path -> !path.getFileName().toString().endsWith(".lock"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                String name = gitDir.relativize(file).toString().replace('\\', '/');
                String text = Files.readString(file).trim();
                if (text.isEmpty() || text.startsWith("ref: ")) {
                    continue;
                }
                refs.put(name, ObjectId.parse(text));
            }
        }
        return refs;
    }

    public synchronized ObjectId writeTree(List<TreeEntry> entries) throws IOException {
        return put("tree", GitObjects.formatTree(entries));
    }

    public synchronized ObjectId writeCommit(ObjectId tree, List<ObjectId> parents, Signature author, Signature committer, String message)
            throws IOException {
        return put("commit", GitObjects.formatCommit(tree, parents, author, committer, message));
    }

    /**
     * Builds a tree from repo-relative paths. Paths overlay the parent commit's tree
     * when {@code parentTree} is present, so a later commit keeps files it does not mention.
     */
    public synchronized ObjectId buildTree(Optional<ObjectId> parentTree, Map<String, TreeEntry> files) throws IOException {
        Map<String, TreeEntry> flat = new LinkedHashMap<>();
        if (parentTree.isPresent()) {
            flatten(parentTree.get(), "", flat);
        }
        for (Map.Entry<String, TreeEntry> file : files.entrySet()) {
            checkPath(file.getKey());
            flat.put(file.getKey(), file.getValue());
        }
        return writeNested(flat);
    }

    public synchronized Set<ObjectId> closure(Iterable<ObjectId> roots) throws IOException {
        Set<ObjectId> seen = new LinkedHashSet<>();
        ArrayDeque<ObjectId> stack = new ArrayDeque<>();
        for (ObjectId root : roots) {
            stack.add(root);
        }
        while (!stack.isEmpty()) {
            ObjectId id = stack.removeLast();
            if (!seen.add(id)) {
                continue;
            }
            Optional<GitObject> loaded = read(id);
            if (loaded.isEmpty()) {
                throw new ProtocolException("missing object " + id.hex());
            }
            GitObject object = loaded.get();
            switch (object.type()) {
                case "commit" -> {
                    CommitData commit = GitObjects.parseCommit(object.content());
                    stack.add(commit.tree());
                    commit.parents().forEach(stack::add);
                }
                case "tree" -> GitObjects.parseTree(object.content()).forEach(entry -> stack.add(entry.id()));
                case "tag" -> GitObjects.tagTarget(object.content()).ifPresent(stack::add);
                case "blob" -> {
                }
                default -> {
                }
            }
        }
        return seen;
    }

    /** True when {@code ancestor} is {@code descendant} or can be reached by following commit parents. */
    public synchronized boolean isAncestor(ObjectId ancestor, ObjectId descendant) throws IOException {
        if (ancestor.equals(descendant)) {
            return true;
        }
        ArrayDeque<ObjectId> queue = new ArrayDeque<>();
        Set<ObjectId> seen = new LinkedHashSet<>();
        queue.add(descendant);
        while (!queue.isEmpty()) {
            ObjectId id = queue.removeFirst();
            if (!seen.add(id)) {
                continue;
            }
            Optional<GitObject> object = read(id);
            if (object.isEmpty() || !"commit".equals(object.get().type())) {
                continue;
            }
            for (ObjectId parent : GitObjects.parseCommit(object.get().content()).parents()) {
                if (parent.equals(ancestor)) {
                    return true;
                }
                queue.add(parent);
            }
        }
        return false;
    }

    public synchronized ObjectId fullyPeeled(ObjectId id) throws IOException {
        ObjectId current = id;
        for (int i = 0; i < 20; i++) {
            Optional<GitObject> object = read(current);
            if (object.isEmpty() || !"tag".equals(object.get().type())) {
                return current;
            }
            current = GitObjects.tagTarget(object.get().content()).orElse(current);
        }
        return current;
    }

    public record Head(String symbolic, ObjectId target) {
    }

    private ObjectId writeNested(Map<String, TreeEntry> files) throws IOException {
        Dir root = new Dir();
        for (Map.Entry<String, TreeEntry> file : files.entrySet()) {
            String[] parts = file.getKey().split("/");
            Dir dir = root;
            for (int i = 0; i < parts.length - 1; i++) {
                dir = dir.dirs.computeIfAbsent(parts[i], ignored -> new Dir());
            }
            dir.files.put(parts[parts.length - 1], file.getValue());
        }
        return writeDir(root);
    }

    private ObjectId writeDir(Dir dir) throws IOException {
        List<TreeEntry> entries = new ArrayList<>();
        for (Map.Entry<String, Dir> child : dir.dirs.entrySet()) {
            entries.add(new TreeEntry("40000", child.getKey(), writeDir(child.getValue())));
        }
        for (Map.Entry<String, TreeEntry> file : dir.files.entrySet()) {
            TreeEntry leaf = file.getValue();
            entries.add(new TreeEntry(leaf.mode(), file.getKey(), leaf.id()));
        }
        entries.sort(Comparator.comparing(TreeEntry::sortKey, java.util.Arrays::compareUnsigned));
        return writeTree(entries);
    }

    private void flatten(ObjectId treeId, String prefix, Map<String, TreeEntry> out) throws IOException {
        GitObject tree = read(treeId).orElseThrow(() -> new ProtocolException("missing tree " + treeId.hex()));
        if (!"tree".equals(tree.type())) {
            throw new ProtocolException(treeId.hex() + " is not a tree");
        }
        for (TreeEntry entry : GitObjects.parseTree(tree.content())) {
            String path = prefix.isEmpty() ? entry.name() : prefix + "/" + entry.name();
            if (entry.isTree()) {
                flatten(entry.id(), path, out);
            } else {
                out.put(path, entry);
            }
        }
    }

    private Path objectPath(ObjectId id) {
        String hex = id.hex();
        return gitDir.resolve("objects").resolve(hex.substring(0, 2)).resolve(hex.substring(2));
    }

    private Path refPath(String name) {
        RefName.check(name);
        Path file = gitDir.resolve(name).normalize();
        if (!file.startsWith(gitDir.normalize())) {
            throw new IllegalArgumentException("ref escapes the repository");
        }
        return file;
    }

    private static void checkPath(String path) {
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains("\0")) {
            throw new IllegalArgumentException("invalid path: " + path);
        }
        for (String part : path.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("invalid path: " + path);
            }
        }
    }

    private static int indexOf(byte[] data, byte needle) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }

    private static final class Dir {
        private final Map<String, Dir> dirs = new LinkedHashMap<>();
        private final Map<String, TreeEntry> files = new LinkedHashMap<>();
    }
}
