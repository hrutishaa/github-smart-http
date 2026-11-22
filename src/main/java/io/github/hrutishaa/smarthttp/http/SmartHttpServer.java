package io.github.hrutishaa.smarthttp.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.hrutishaa.smarthttp.Agent;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;
import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import io.github.hrutishaa.smarthttp.protocol.ProtocolV2;
import io.github.hrutishaa.smarthttp.protocol.ReceivePack;
import io.github.hrutishaa.smarthttp.protocol.UploadPack;
import io.github.hrutishaa.smarthttp.store.Repository;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stateless smart HTTP endpoint. Each request names the repository in the path
 * ({@code /name.git/info/refs}, {@code /name.git/git-upload-pack},
 * {@code /name.git/git-receive-pack}) and carries its own pkt-line body.
 * There is no authentication: bind it to loopback.
 */
public final class SmartHttpServer implements AutoCloseable {
    public static final int MAX_BODY = 32 * 1024 * 1024;

    private final Path root;
    private final HttpServer server;
    private final ExecutorService executor;
    private final boolean verbose;
    private final Map<Path, Repository> open = new HashMap<>();
    private final Deque<String> errors = new ArrayDeque<>();

    private SmartHttpServer(Path root, HttpServer server, ExecutorService executor, boolean verbose) {
        this.root = root;
        this.server = server;
        this.executor = executor;
        this.verbose = verbose;
    }

    public static SmartHttpServer start(Path root, String host, int port, boolean verbose) throws IOException {
        Path absolute = root.toAbsolutePath().normalize();
        Files.createDirectories(absolute);
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        ExecutorService executor = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "smart-http");
            thread.setDaemon(true);
            return thread;
        });
        SmartHttpServer smart = new SmartHttpServer(absolute, server, executor, verbose);
        server.createContext("/", smart::handle);
        server.setExecutor(executor);
        server.start();
        return smart;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public Path root() {
        return root;
    }

    public synchronized List<String> recentErrors() {
        return List.copyOf(errors);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = normalize(exchange.getRequestURI().getPath());
        try {
            if ("/".equals(path) && "GET".equals(method)) {
                send(exchange, 200, "text/plain; charset=utf-8", index().getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.endsWith("/info/refs")) {
                if (!"GET".equals(method)) {
                    send(exchange, 405, "text/plain; charset=utf-8", "method not allowed\n".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                infoRefs(exchange, repoName(path, "/info/refs"));
                return;
            }
            if (path.endsWith("/git-upload-pack")) {
                service(exchange, method, repoName(path, "/git-upload-pack"), true);
                return;
            }
            if (path.endsWith("/git-receive-pack")) {
                service(exchange, method, repoName(path, "/git-receive-pack"), false);
                return;
            }
            send(exchange, 404, "text/plain; charset=utf-8", "not found\n".getBytes(StandardCharsets.UTF_8));
        } catch (HttpStatus status) {
            send(exchange, status.code, "text/plain; charset=utf-8", (status.getMessage() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (ProtocolException error) {
            remember(error);
            send(exchange, 400, "text/plain; charset=utf-8", (error.getMessage() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception error) {
            remember(error);
            send(exchange, 500, "text/plain; charset=utf-8", "internal error\n".getBytes(StandardCharsets.UTF_8));
        }
    }

    private void infoRefs(HttpExchange exchange, String repoName) throws IOException {
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        String service = query.get("service");
        Path gitDir = resolve(repoName);
        if (!isRepo(gitDir)) {
            throw new HttpStatus(404, "repository not found");
        }
        Repository repo = open(gitDir);
        if (service == null) {
            send(exchange, 200, "text/plain; charset=utf-8", dumbRefs(repo));
            return;
        }
        boolean version2 = protocolToken(exchange, "version=2");
        boolean version1 = protocolToken(exchange, "version=1");
        if ("git-upload-pack".equals(service)) {
            byte[] body = version2 ? ProtocolV2.advertise() : UploadPack.advertise(repo, version1);
            send(exchange, 200, MediaTypes.UPLOAD_ADVERTISEMENT, body);
            return;
        }
        if ("git-receive-pack".equals(service)) {
            send(exchange, 200, MediaTypes.RECEIVE_ADVERTISEMENT, ReceivePack.advertise(repo));
            return;
        }
        throw new HttpStatus(403, "service not enabled");
    }

    private void service(HttpExchange exchange, String method, String repoName, boolean upload) throws IOException {
        if (!"POST".equals(method)) {
            send(exchange, 405, "text/plain; charset=utf-8", "method not allowed\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String expected = upload ? MediaTypes.UPLOAD_REQUEST : MediaTypes.RECEIVE_REQUEST;
        String actual = exchange.getRequestHeaders().getFirst("Content-Type");
        byte[] body = readLimited(exchange.getRequestBody(), MAX_BODY);
        if (!MediaTypes.matches(actual, expected)) {
            throw new HttpStatus(415, "unsupported content type");
        }
        Path gitDir = resolve(repoName);
        if (!isRepo(gitDir)) {
            throw new HttpStatus(404, "repository not found");
        }
        Repository repo = open(gitDir);
        String resultType = upload ? MediaTypes.UPLOAD_RESULT : MediaTypes.RECEIVE_RESULT;
        try {
            byte[] result;
            if (upload && protocolToken(exchange, "version=2")) {
                result = ProtocolV2.respond(repo, body);
            } else if (upload) {
                result = UploadPack.respond(repo, body);
            } else {
                result = ReceivePack.respond(repo, body);
            }
            send(exchange, 200, resultType, result);
        } catch (ProtocolException error) {
            remember(error);
            send(exchange, 200, resultType, PktLineWriter.error(error.getMessage()));
        }
    }

    private byte[] dumbRefs(Repository repo) throws IOException {
        StringBuilder text = new StringBuilder();
        for (var ref : repo.listRefs().entrySet()) {
            text.append(ref.getValue().hex()).append('\t').append(ref.getKey()).append('\n');
            var peeled = repo.fullyPeeled(ref.getValue());
            if (!peeled.equals(ref.getValue())) {
                text.append(peeled.hex()).append('\t').append(ref.getKey()).append("^{}\n");
            }
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private String index() throws IOException {
        StringBuilder text = new StringBuilder();
        text.append(Agent.NAME).append('\n');
        text.append("smart HTTP learning server\n");
        text.append("repositories:\n");
        List<String> names = new ArrayList<>();
        collect(root, root, 0, names);
        if (names.isEmpty()) {
            text.append("  (none)\n");
        }
        for (String name : names) {
            text.append("  ").append(name).append('\n');
        }
        return text.toString();
    }

    private void collect(Path root, Path dir, int depth, List<String> names) throws IOException {
        if (depth > 4 || !Files.isDirectory(dir)) {
            return;
        }
        try (var stream = Files.list(dir)) {
            for (Path child : stream.sorted().toList()) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                if (isRepo(child)) {
                    names.add(root.relativize(child).toString().replace('\\', '/'));
                } else {
                    collect(root, child, depth + 1, names);
                }
            }
        }
    }

    private synchronized Repository open(Path gitDir) throws IOException {
        Repository existing = open.get(gitDir);
        if (existing != null) {
            return existing;
        }
        Repository repo = Repository.open(gitDir);
        open.put(gitDir, repo);
        return repo;
    }

    private Path resolve(String repoName) throws IOException {
        if (repoName == null || repoName.isBlank()) {
            throw new HttpStatus(404, "repository not found");
        }
        Path resolved = root;
        for (String segment : repoName.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment) || segment.indexOf('\\') >= 0) {
                throw new HttpStatus(400, "invalid repository path");
            }
            resolved = resolved.resolve(segment);
        }
        resolved = resolved.normalize();
        if (!resolved.startsWith(root)) {
            throw new HttpStatus(400, "invalid repository path");
        }
        if (Files.exists(resolved)) {
            Path real = resolved.toRealPath();
            if (!real.startsWith(root.toRealPath())) {
                throw new HttpStatus(400, "invalid repository path");
            }
            return real;
        }
        return resolved;
    }

    private static boolean isRepo(Path dir) {
        return Files.isRegularFile(dir.resolve("HEAD")) && Files.isDirectory(dir.resolve("objects"));
    }

    private static String repoName(String path, String suffix) {
        String trimmed = path.substring(1, path.length() - suffix.length());
        if (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        if (path.length() > 1 && path.endsWith("/")) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> values = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            String key = urlDecode(eq < 0 ? part : part.substring(0, eq));
            String value = eq < 0 ? "" : urlDecode(part.substring(eq + 1));
            values.put(key, value);
        }
        return values;
    }

    private static String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static boolean protocolToken(HttpExchange exchange, String token) {
        String header = exchange.getRequestHeaders().getFirst("Git-Protocol");
        if (header == null) {
            return false;
        }
        for (String part : header.split(":")) {
            if (part.trim().equals(token)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                return out.toByteArray();
            }
            total += n;
            if (total > max) {
                throw new HttpStatus(413, "request body is too large");
            }
            out.write(buf, 0, n);
        }
    }

    private void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        if (verbose) {
            System.err.println(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " -> " + status + " " + body.length);
        }
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, max-age=0, must-revalidate");
        exchange.getResponseHeaders().set("Pragma", "no-cache");
        exchange.getResponseHeaders().set("Expires", "Fri, 01 Jan 1980 00:00:00 GMT");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private synchronized void remember(Exception error) {
        if (verbose) {
            error.printStackTrace(System.err);
        }
        errors.addLast(error.getClass().getSimpleName() + ": " + error.getMessage());
        while (errors.size() > 20) {
            errors.removeFirst();
        }
    }

    private static final class HttpStatus extends RuntimeException {
        private final int code;

        private HttpStatus(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
