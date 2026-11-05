package io.github.hrutishaa.smarthttp;

import io.github.hrutishaa.smarthttp.http.SmartHttpClient;
import io.github.hrutishaa.smarthttp.model.CommitData;
import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.GitObjects;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.model.Signature;
import io.github.hrutishaa.smarthttp.model.TreeEntry;
import io.github.hrutishaa.smarthttp.protocol.ProtocolV2;
import io.github.hrutishaa.smarthttp.protocol.UploadPack;
import io.github.hrutishaa.smarthttp.store.Repository;
import io.github.hrutishaa.smarthttp.wire.WireText;
import io.github.hrutishaa.smarthttp.http.SmartHttpServer;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Command line for the learning server and the v1 client. */
public final class Main {
    static final String DEFAULT_AUTHOR = "Hrutishaa Nanduti <hrutishaa@users.noreply.github.com>";

    private Main() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            System.err.println(message);
            code = 1;
        }
        System.exit(code);
    }

    static int run(String[] args) throws Exception {
        if (args.length == 0 || "help".equals(args[0]) || "--help".equals(args[0])) {
            usage();
            return args.length == 0 ? 2 : 0;
        }
        return switch (args[0]) {
            case "serve" -> serve(args);
            case "init" -> init(args);
            case "commit" -> commit(args);
            case "log" -> log(args);
            case "refs" -> refs(args);
            case "fetch" -> fetch(args);
            case "push" -> push(args);
            case "explain" -> explain();
            default -> {
                usage();
                yield 2;
            }
        };
    }

    private static int serve(String[] args) throws Exception {
        Map<String, String> file = dotenv(Path.of(".env"));
        String host = null;
        String portText = null;
        String rootText = null;
        boolean verbose = false;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = requireValue(args, ++i, "--host");
                case "--port" -> portText = requireValue(args, ++i, "--port");
                case "--root" -> rootText = requireValue(args, ++i, "--root");
                case "--verbose", "-v" -> verbose = true;
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        host = first(host, "SMART_HTTP_HOST", file, "127.0.0.1");
        portText = first(portText, "SMART_HTTP_PORT", file, "8080");
        rootText = first(rootText, "SMART_HTTP_ROOT", file, "repos");
        int port = Integer.parseInt(portText);
        try (SmartHttpServer server = SmartHttpServer.start(Path.of(rootText), host, port, verbose)) {
            System.out.println("smart HTTP listening on http://" + host + ":" + server.port() + "/");
            System.out.println("repository root " + server.root());
            Thread.currentThread().join();
        }
        return 0;
    }

    private static int init(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: init <repo>");
        }
        Repository repo = Repository.init(Path.of(args[1]));
        System.out.println("initialized " + repo.gitDir());
        return 0;
    }

    private static int commit(String[] args) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("usage: commit <repo> -m <message> [--author Name <email>] <file>...");
        }
        Path dir = Path.of(args[1]);
        String message = null;
        String author = DEFAULT_AUTHOR;
        List<String> files = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "-m", "--message" -> message = requireValue(args, ++i, "--message");
                case "--author" -> author = requireValue(args, ++i, "--author");
                default -> {
                    if (args[i].startsWith("-")) {
                        throw new IllegalArgumentException("unknown argument " + args[i]);
                    }
                    files.add(args[i]);
                }
            }
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("commit needs -m <message>");
        }
        if (files.isEmpty()) {
            throw new IllegalArgumentException("commit needs at least one file");
        }
        Repository repo = Repository.open(dir);
        Map<String, TreeEntry> added = new LinkedHashMap<>();
        for (String name : files) {
            added.put(name, storeFile(repo, name));
        }
        Optional<ObjectId> parent = repo.resolveRef("HEAD");
        Optional<ObjectId> parentTree = Optional.empty();
        List<ObjectId> parents = new ArrayList<>();
        if (parent.isPresent()) {
            parents.add(parent.get());
            GitObject commitObject = repo.read(parent.get()).orElseThrow();
            parentTree = Optional.of(GitObjects.parseCommit(commitObject.content()).tree());
        }
        ObjectId tree = repo.buildTree(parentTree, added);
        Signature signature = Signature.parseIdentity(author, Instant.now().getEpochSecond(), zone());
        ObjectId commit = repo.writeCommit(tree, parents, signature, signature, message);
        Repository.Head head = repo.readHead();
        String branch = head.symbolic() == null ? "refs/heads/main" : head.symbolic();
        repo.updateRef(branch, commit);
        if (head.symbolic() == null) {
            repo.setSymbolicHead(branch);
        }
        System.out.println(commit.hex() + " " + branch);
        return 0;
    }

    private static TreeEntry storeFile(Repository repo, String name) throws IOException {
        if (name.isBlank() || name.startsWith("/") || name.contains("\\") || name.contains("\0")) {
            throw new IllegalArgumentException("use a relative repo path: " + name);
        }
        for (String part : name.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("use a relative repo path: " + name);
            }
        }
        Path path = Path.of(name);
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("file not found: " + name);
        }
        if (Files.isDirectory(path)) {
            throw new IllegalArgumentException("pass files, not a directory: " + name);
        }
        String mode;
        byte[] content;
        if (Files.isSymbolicLink(path)) {
            mode = "120000";
            content = Files.readSymbolicLink(path).toString().getBytes(StandardCharsets.UTF_8);
        } else {
            mode = Files.isExecutable(path) ? "100755" : "100644";
            content = Files.readAllBytes(path);
        }
        String component = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
        return new TreeEntry(mode, component, repo.put("blob", content));
    }

    private static int log(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: log <repo>");
        }
        Repository repo = Repository.open(Path.of(args[1]));
        Optional<ObjectId> id = repo.resolveRef("HEAD");
        if (id.isEmpty()) {
            System.out.println("no commits on HEAD");
            return 0;
        }
        int remaining = 20;
        while (id.isPresent() && remaining-- > 0) {
            GitObject object = repo.read(id.get()).orElseThrow();
            CommitData commit = GitObjects.parseCommit(object.content());
            System.out.println("commit " + id.get().hex());
            System.out.println("Author: " + commit.author());
            System.out.println();
            for (String line : commit.message().split("\n", -1)) {
                System.out.println("    " + line);
            }
            System.out.println();
            id = commit.parents().isEmpty() ? Optional.empty() : Optional.of(commit.parents().get(0));
        }
        return 0;
    }

    private static int refs(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: refs <repo>");
        }
        Repository repo = Repository.open(Path.of(args[1]));
        Repository.Head head = repo.readHead();
        if (head.symbolic() != null) {
            String target = head.target() == null ? "unborn" : head.target().hex();
            System.out.println(target + " HEAD -> " + head.symbolic());
        } else if (head.target() != null) {
            System.out.println(head.target().hex() + " HEAD");
        }
        for (var ref : repo.listRefs().entrySet()) {
            System.out.println(ref.getValue().hex() + " " + ref.getKey());
        }
        return 0;
    }

    private static int fetch(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("usage: fetch <url> <repo>");
        }
        Repository repo = Repository.open(Path.of(args[2]));
        SmartHttpClient.FetchOutcome outcome = new SmartHttpClient().fetch(URI.create(args[1]), repo);
        if (outcome.upToDate()) {
            System.out.println("Already up to date.");
            return 0;
        }
        System.out.println("received " + outcome.objects() + " objects");
        for (String ref : outcome.updatedRefs()) {
            System.out.println("  " + ref);
        }
        return 0;
    }

    private static int push(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("usage: push <repo> <url>");
        }
        Repository repo = Repository.open(Path.of(args[1]));
        SmartHttpClient.PushOutcome outcome = new SmartHttpClient().push(URI.create(args[2]), repo);
        if (!outcome.sent()) {
            System.out.println("Everything up-to-date");
            return 0;
        }
        System.out.println("unpack " + outcome.report().unpack());
        for (var ref : outcome.report().refs()) {
            System.out.println((ref.ok() ? "ok " : "ng ") + ref.name() + (ref.message().isEmpty() ? "" : " " + ref.message()));
        }
        return outcome.report().ok() ? 0 : 1;
    }

    private static int explain() throws IOException {
        Path dir = Files.createTempDirectory("smart-http-sample");
        Repository repo = Repository.init(dir);
        ObjectId blob = repo.put("blob", "hello smart http\n".getBytes(StandardCharsets.UTF_8));
        ObjectId tree = repo.writeTree(List.of(new TreeEntry("100644", "README.md", blob)));
        Signature signature = Signature.parseIdentity(DEFAULT_AUTHOR, 1_700_000_000L, "+0000");
        ObjectId commit = repo.writeCommit(tree, List.of(), signature, signature, "explain the wire");
        repo.updateRef("refs/heads/main", commit);
        System.out.println("blob  " + blob.hex());
        System.out.println("tree  " + tree.hex());
        System.out.println("commit " + commit.hex());
        System.out.println();
        System.out.println("# GET /demo.git/info/refs?service=git-upload-pack");
        System.out.println(WireText.annotate(UploadPack.advertise(repo, false)));
        System.out.println("# POST /demo.git/git-upload-pack");
        io.github.hrutishaa.smarthttp.pktline.PktLineWriter request = new io.github.hrutishaa.smarthttp.pktline.PktLineWriter();
        request.line("want " + commit.hex() + " side-band-64k ofs-delta agent=" + Agent.NAME);
        request.flush();
        request.line("done");
        System.out.println(WireText.annotate(request.toByteArray()));
        System.out.println("# response");
        System.out.println(WireText.annotate(UploadPack.respond(repo, request.toByteArray())));
        System.out.println("# GET info/refs with Git-Protocol: version=2");
        System.out.println(WireText.annotate(ProtocolV2.advertise()));
        return 0;
    }

    private static String zone() {
        ZoneOffset offset = ZoneId.systemDefault().getRules().getOffset(Instant.now());
        int seconds = offset.getTotalSeconds();
        char sign = seconds < 0 ? '-' : '+';
        seconds = Math.abs(seconds);
        return String.format("%c%02d%02d", sign, seconds / 3600, (seconds % 3600) / 60);
    }

    private static String first(String flag, String key, Map<String, String> file, String fallback) {
        if (flag != null && !flag.isBlank()) {
            return flag;
        }
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env;
        }
        String fromFile = file.get(key);
        if (fromFile != null && !fromFile.isBlank()) {
            return fromFile;
        }
        return fallback;
    }

    private static Map<String, String> dotenv(Path file) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return values;
        }
        for (String line : Files.readAllLines(file)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains("=")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            String key = trimmed.substring(0, eq).trim();
            if (!key.startsWith("SMART_HTTP_")) {
                continue;
            }
            String value = trimmed.substring(eq + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            } else if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(key, value);
        }
        return values;
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException(flag + " needs a value");
        }
        return args[index];
    }

    private static void usage() {
        System.out.println("""
                github-smart-http — Git smart HTTP, small enough to read

                serve [--host 127.0.0.1] [--port 8080] [--root repos] [--verbose]
                init <repo>
                commit <repo> -m <message> [--author "Name <email>"] <file>...
                log <repo>
                refs <repo>
                push <repo> <http-url>
                fetch <http-url> <repo>
                explain

                URLs look like http://127.0.0.1:8080/demo.git
                The server creates nothing on its own: init the bare repo under --root first.
                """);
    }

}
