package io.github.hrutishaa.smarthttp.http;

import io.github.hrutishaa.smarthttp.Agent;
import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.pack.PackReader;
import io.github.hrutishaa.smarthttp.pack.PackWriter;
import io.github.hrutishaa.smarthttp.pktline.PktLineWriter;
import io.github.hrutishaa.smarthttp.protocol.Advertisement;
import io.github.hrutishaa.smarthttp.protocol.ProtocolException;
import io.github.hrutishaa.smarthttp.protocol.ReceivePack;
import io.github.hrutishaa.smarthttp.protocol.RefAdvertiser;
import io.github.hrutishaa.smarthttp.protocol.UploadPack;
import io.github.hrutishaa.smarthttp.store.Repository;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Speaks protocol v1 smart HTTP. Discovery is a GET; the pack moves in one POST.
 * The client does not send {@code Git-Protocol: version=2}, so the conversation
 * stays on the classic pkt-line ref advertisement.
 */
public final class SmartHttpClient {
    private final HttpClient http;
    private final Trace trace;

    public SmartHttpClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build(),
                Trace.NONE);
    }

    public SmartHttpClient(HttpClient http, Trace trace) {
        this.http = http;
        this.trace = trace == null ? Trace.NONE : trace;
    }

    public FetchOutcome fetch(URI remote, Repository local) throws IOException, InterruptedException {
        byte[] advertisementBytes = get(remote, "/info/refs?service=git-upload-pack", MediaTypes.UPLOAD_ADVERTISEMENT);
        Advertisement advertisement = RefAdvertiser.parse(advertisementBytes, "git-upload-pack");
        List<ObjectId> wants = new ArrayList<>();
        synchronized (local) {
            for (Advertisement.Ref ref : advertisement.refs()) {
                if ("HEAD".equals(ref.name()) || ref.name().endsWith("^{}")) {
                    continue;
                }
                if (!local.contains(ref.id()) && wants.stream().noneMatch(ref.id()::equals)) {
                    wants.add(ref.id());
                }
            }
        }
        int received = 0;
        if (!wants.isEmpty()) {
            List<ObjectId> haves = new ArrayList<>();
            synchronized (local) {
                for (ObjectId id : local.listRefs().values()) {
                    if (local.contains(id)) {
                        haves.add(id);
                    }
                }
            }
            byte[] request = wantRequest(wants, haves);
            byte[] response = post(remote, "/git-upload-pack", MediaTypes.UPLOAD_REQUEST, MediaTypes.UPLOAD_RESULT, request);
            byte[] pack = UploadPack.readPack(response);
            List<GitObject> objects = PackReader.read(pack, id -> {
                try {
                    return local.read(id);
                } catch (IOException e) {
                    throw new ProtocolException("could not read " + id.hex(), e);
                }
            });
            synchronized (local) {
                for (GitObject object : objects) {
                    local.put(object.type(), object.content());
                }
            }
            received = objects.size();
        }
        List<String> updated = new ArrayList<>();
        synchronized (local) {
            if (advertisement.headTarget() != null) {
                local.setSymbolicHead(advertisement.headTarget());
            }
            for (Advertisement.Ref ref : advertisement.refs()) {
                if ("HEAD".equals(ref.name()) || ref.name().endsWith("^{}")) {
                    continue;
                }
                Optional<ObjectId> current = local.resolveRef(ref.name());
                if (current.isEmpty() || !current.get().equals(ref.id())) {
                    local.updateRef(ref.name(), ref.id());
                    updated.add(ref.name());
                }
            }
        }
        return new FetchOutcome(received, updated);
    }

    /** Deletes one remote ref. The expected old id is whatever discovery just advertised. */
    public PushOutcome delete(URI remote, String refName) throws IOException, InterruptedException {
        byte[] advertisementBytes = get(remote, "/info/refs?service=git-receive-pack", MediaTypes.RECEIVE_ADVERTISEMENT);
        Advertisement remoteRefs = RefAdvertiser.parse(advertisementBytes, "git-receive-pack");
        ObjectId current = remoteRefs.ref(refName).orElseThrow(() -> new ProtocolException("remote has no " + refName));
        byte[] request = commandRequest(List.of(new ReceivePack.Command(current, ObjectId.ZERO, refName)), new byte[0]);
        byte[] response = post(remote, "/git-receive-pack", MediaTypes.RECEIVE_REQUEST, MediaTypes.RECEIVE_RESULT, request);
        return new PushOutcome(true, ReceivePack.readReport(response));
    }

    public PushOutcome push(URI remote, Repository local) throws IOException, InterruptedException {
        byte[] advertisementBytes = get(remote, "/info/refs?service=git-receive-pack", MediaTypes.RECEIVE_ADVERTISEMENT);
        Advertisement remoteRefs = RefAdvertiser.parse(advertisementBytes, "git-receive-pack");
        List<ReceivePack.Command> commands = new ArrayList<>();
        synchronized (local) {
            for (var ref : local.listRefs().entrySet()) {
                ObjectId remoteId = remoteRefs.ref(ref.getKey()).orElse(ObjectId.ZERO);
                if (remoteId.equals(ref.getValue())) {
                    continue;
                }
                commands.add(new ReceivePack.Command(remoteId, ref.getValue(), ref.getKey()));
            }
            if (commands.isEmpty()) {
                return new PushOutcome(false, new ReceivePack.Report("ok", List.of()));
            }
            boolean deletesOnly = commands.stream().allMatch(command -> command.newId().isZero());
            byte[] pack = deletesOnly ? new byte[0] : packFor(local, commands);
            byte[] request = commandRequest(commands, pack);
            byte[] response = post(remote, "/git-receive-pack", MediaTypes.RECEIVE_REQUEST, MediaTypes.RECEIVE_RESULT, request);
            return new PushOutcome(true, ReceivePack.readReport(response));
        }
    }

    private byte[] packFor(Repository local, List<ReceivePack.Command> commands) throws IOException {
        Set<ObjectId> tips = new LinkedHashSet<>();
        for (ReceivePack.Command command : commands) {
            if (!command.newId().isZero()) {
                tips.add(command.newId());
            }
        }
        Set<ObjectId> send = new LinkedHashSet<>(local.closure(tips));
        for (ReceivePack.Command command : commands) {
            if (!command.oldId().isZero() && local.contains(command.oldId())) {
                send.removeAll(local.closure(List.of(command.oldId())));
            }
        }
        List<GitObject> objects = new ArrayList<>();
        for (ObjectId id : send) {
            objects.add(local.read(id).orElseThrow(() -> new ProtocolException("missing object " + id.hex())));
        }
        return PackWriter.write(objects);
    }

    private static byte[] wantRequest(List<ObjectId> wants, List<ObjectId> haves) {
        PktLineWriter writer = new PktLineWriter();
        writer.line("want " + wants.get(0).hex() + " side-band-64k ofs-delta agent=" + Agent.NAME);
        for (int i = 1; i < wants.size(); i++) {
            writer.line("want " + wants.get(i).hex());
        }
        writer.flush();
        for (ObjectId have : haves) {
            if (!have.equals(wants.get(0)) && wants.stream().noneMatch(have::equals)) {
                writer.line("have " + have.hex());
            }
        }
        writer.line("done");
        return writer.toByteArray();
    }

    private static byte[] commandRequest(List<ReceivePack.Command> commands, byte[] pack) {
        PktLineWriter writer = new PktLineWriter();
        for (int i = 0; i < commands.size(); i++) {
            ReceivePack.Command command = commands.get(i);
            String text = command.oldId().hex() + " " + command.newId().hex() + " " + command.name();
            if (i == 0) {
                byte[] left = text.getBytes(StandardCharsets.UTF_8);
                byte[] caps = ("report-status delete-refs agent=" + Agent.NAME + "\n").getBytes(StandardCharsets.UTF_8);
                byte[] payload = new byte[left.length + 1 + caps.length];
                System.arraycopy(left, 0, payload, 0, left.length);
                payload[left.length] = 0;
                System.arraycopy(caps, 0, payload, left.length + 1, caps.length);
                writer.data(payload);
            } else {
                writer.line(text);
            }
        }
        writer.flush();
        if (pack.length > 0) {
            writer.raw(pack);
        }
        return writer.toByteArray();
    }

    private byte[] get(URI remote, String suffix, String contentType) throws IOException, InterruptedException {
        URI uri = child(remote, suffix);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(60))
                .header("User-Agent", Agent.NAME)
                .GET()
                .build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        trace.onExchange("GET", uri, new byte[0], response.statusCode(), response.body());
        ensure(uri, response, contentType);
        return response.body();
    }

    private byte[] post(URI remote, String suffix, String requestType, String responseType, byte[] body)
            throws IOException, InterruptedException {
        URI uri = child(remote, suffix);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(2))
                .header("User-Agent", Agent.NAME)
                .header("Content-Type", requestType)
                .header("Accept", responseType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        trace.onExchange("POST", uri, body, response.statusCode(), response.body());
        ensure(uri, response, responseType);
        return response.body();
    }

    private static void ensure(URI uri, HttpResponse<byte[]> response, String contentType) {
        if (response.statusCode() != 200) {
            String text = new String(response.body(), StandardCharsets.UTF_8);
            throw new ProtocolException("HTTP " + response.statusCode() + " from " + uri + ": " + text.trim());
        }
        if (!MediaTypes.matches(response.headers().firstValue("Content-Type").orElse(""), contentType)) {
            throw new ProtocolException("expected " + contentType + " from " + uri);
        }
    }

    private static URI child(URI remote, String suffix) {
        String base = remote.toString();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + suffix);
    }

    public record FetchOutcome(int objects, List<String> updatedRefs) {
        public FetchOutcome {
            updatedRefs = List.copyOf(updatedRefs);
        }

        public boolean upToDate() {
            return objects == 0 && updatedRefs.isEmpty();
        }
    }

    public record PushOutcome(boolean sent, ReceivePack.Report report) {
    }

    @FunctionalInterface
    public interface Trace {
        Trace NONE = (method, uri, request, status, response) -> {
        };

        void onExchange(String method, URI uri, byte[] request, int status, byte[] response);
    }
}
