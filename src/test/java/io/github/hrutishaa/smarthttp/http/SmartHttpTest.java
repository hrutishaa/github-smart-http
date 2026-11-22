package io.github.hrutishaa.smarthttp.http;

import io.github.hrutishaa.smarthttp.model.GitObject;
import io.github.hrutishaa.smarthttp.model.GitObjects;
import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.model.Signature;
import io.github.hrutishaa.smarthttp.model.TreeEntry;
import io.github.hrutishaa.smarthttp.protocol.UploadPack;
import io.github.hrutishaa.smarthttp.store.Repository;
import io.github.hrutishaa.smarthttp.wire.WireText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmartHttpTest {
    @Test
    void pushFetchNegotiationAndNonFastForward(@TempDir Path root) throws Exception {
        Repository origin = Repository.init(root.resolve("demo.git"));
        try (SmartHttpServer server = SmartHttpServer.start(root, "127.0.0.1", 0, false)) {
            URI remote = URI.create("http://127.0.0.1:" + server.port() + "/demo.git");
            Repository local = Repository.init(root.resolve("local.git"));
            ObjectId first = commitFile(local, "README.md", "hello smart http\n", "first");
            SmartHttpClient client = new SmartHttpClient();
            SmartHttpClient.PushOutcome push = client.push(remote, local);
            assertTrue(push.report().ok(), push.report().toString());
            assertEquals(first, origin.resolveRef("refs/heads/main").orElseThrow());

            Repository other = Repository.init(root.resolve("other.git"));
            SmartHttpClient.FetchOutcome fetch = client.fetch(remote, other);
            assertEquals(3, fetch.objects());
            assertEquals(first, other.resolveRef("refs/heads/main").orElseThrow());
            assertEquals("refs/heads/main", other.readHead().symbolic());

            ObjectId second = commitFile(local, "notes.txt", "more\n", "second");
            assertTrue(client.push(remote, local).report().ok());
            SmartHttpClient.FetchOutcome incremental = client.fetch(remote, other);
            assertEquals(3, incremental.objects());
            assertEquals(second, other.resolveRef("refs/heads/main").orElseThrow());
            assertTrue(client.fetch(remote, other).upToDate());

            Repository sideways = Repository.init(root.resolve("sideways.git"));
            ObjectId blob = sideways.put("blob", "other history\n".getBytes(StandardCharsets.UTF_8));
            ObjectId tree = sideways.writeTree(List.of(new TreeEntry("100644", "README.md", blob)));
            Signature signature = Signature.parseIdentity("A <a@example.com>", 20, "+0000");
            ObjectId rival = sideways.writeCommit(tree, List.of(), signature, signature, "rival");
            sideways.updateRef("refs/heads/main", rival);
            SmartHttpClient.PushOutcome rejected = client.push(remote, sideways);
            assertFalse(rejected.report().ok());
            assertEquals("non-fast-forward", rejected.report().refs().get(0).message());
            assertEquals(second, origin.resolveRef("refs/heads/main").orElseThrow());
        }
    }

    @Test
    void deleteRefAndDumbInfoRefs(@TempDir Path root) throws Exception {
        Repository origin = Repository.init(root.resolve("demo.git"));
        ObjectId commit = commitFile(origin, "README.md", "v1\n", "tagged");
        origin.updateRef("refs/tags/v1", commit);
        try (SmartHttpServer server = SmartHttpServer.start(root, "127.0.0.1", 0, false)) {
            URI remote = URI.create("http://127.0.0.1:" + server.port() + "/demo.git");
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> dumb = http.send(HttpRequest.newBuilder(URI.create(remote + "/info/refs")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, dumb.statusCode());
            assertTrue(dumb.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"));
            assertTrue(dumb.body().contains(commit.hex() + "\trefs/heads/main\n"));
            assertFalse(dumb.body().contains("HEAD"));

            SmartHttpClient.PushOutcome deleted = new SmartHttpClient().delete(remote, "refs/tags/v1");
            assertTrue(deleted.report().ok(), deleted.report().toString());
            assertTrue(origin.resolveRef("refs/tags/v1").isEmpty());
            assertEquals(commit, origin.resolveRef("refs/heads/main").orElseThrow());
        }
    }

    @Test
    void protocolV2LsRefsAndFetch(@TempDir Path root) throws Exception {
        Repository origin = Repository.init(root.resolve("demo.git"));
        ObjectId commit = commitFile(origin, "README.md", "hello smart http\n", "explain the wire");
        try (SmartHttpServer server = SmartHttpServer.start(root, "127.0.0.1", 0, false)) {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            URI info = URI.create("http://127.0.0.1:" + server.port() + "/demo.git/info/refs?service=git-upload-pack");
            HttpResponse<byte[]> advertised = http.send(HttpRequest.newBuilder(info)
                    .header("Git-Protocol", "version=2").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            String text = WireText.annotate(advertised.body());
            assertTrue(text.startsWith("000eversion 2\n"), text);
            assertFalse(text.contains("# service="));

            byte[] lsRefs = request("ls-refs", List.of("peel", "symrefs", "unborn", "ref-prefix HEAD", "ref-prefix refs/heads/"));
            HttpResponse<byte[]> listed = post(http, server, "/demo.git/git-upload-pack", lsRefs);
            String refs = new String(listed.body(), StandardCharsets.UTF_8);
            assertTrue(refs.contains(commit.hex() + " HEAD symref-target:refs/heads/main\n"), refs);
            assertTrue(refs.contains(commit.hex() + " refs/heads/main\n"), refs);

            byte[] fetch = request("fetch", List.of("ofs-delta", "want " + commit.hex(), "done"));
            HttpResponse<byte[]> packed = post(http, server, "/demo.git/git-upload-pack", fetch);
            byte[] body = packed.body();
            String annotated = WireText.annotate(body);
            assertTrue(annotated.contains("packfile"), annotated);
            assertTrue(annotated.contains("PACK version 2, 3 objects"), annotated);
            Repository empty = Repository.init(root.resolve("empty-client.git"));
            byte[] pack = sidebandPack(body);
            for (GitObject object : UploadPack.objectsIn(pack, empty)) {
                empty.put(object.type(), object.content());
            }
            assertEquals("hello smart http\n",
                    new String(empty.read(GitObjects.id("blob", "hello smart http\n".getBytes(StandardCharsets.UTF_8))).orElseThrow().content(),
                            StandardCharsets.UTF_8));
        }
    }

    @Test
    void missingRepositoryIs404(@TempDir Path root) throws Exception {
        try (SmartHttpServer server = SmartHttpServer.start(root, "127.0.0.1", 0, false)) {
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.port() + "/missing.git/info/refs?service=git-upload-pack"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, response.statusCode());
        }
    }

    @Test
    void readmeQuotesTheSampleAdvertisement() throws Exception {
        String readme = Files.readString(Path.of("README.md"));
        assertTrue(readme.contains("001e# service=git-upload-pack"));
        assertTrue(readme.contains("fdee9c440381fdb910ccea3ec5d20cc951c98653"));
        assertTrue(readme.contains("000eversion 2"));
        assertTrue(readme.contains("side-band-64k"));
        String sample = Files.readString(Path.of("docs/wire/sample.txt"));
        assertTrue(sample.contains("0084fdee9c440381fdb910ccea3ec5d20cc951c98653 HEAD\\0side-band-64k"));
        assertTrue(sample.contains("0008NAK"));
        assertTrue(sample.contains("000eversion 2"));
    }

    private static HttpResponse<byte[]> post(HttpClient http, SmartHttpServer server, String path, byte[] body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Git-Protocol", "version=2")
                .header("Content-Type", MediaTypes.UPLOAD_REQUEST)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static byte[] request(String command, List<String> args) {
        io.github.hrutishaa.smarthttp.pktline.PktLineWriter writer = new io.github.hrutishaa.smarthttp.pktline.PktLineWriter();
        writer.line("command=" + command);
        writer.line("agent=git/2.43.0");
        writer.delim();
        for (String arg : args) {
            writer.line(arg);
        }
        writer.flush();
        return writer.toByteArray();
    }

    private static byte[] sidebandPack(byte[] response) throws Exception {
        var reader = new io.github.hrutishaa.smarthttp.pktline.PktLineReader(new java.io.ByteArrayInputStream(response));
        java.io.ByteArrayOutputStream pack = new java.io.ByteArrayOutputStream();
        while (true) {
            var packet = reader.readRequired();
            if (packet instanceof io.github.hrutishaa.smarthttp.pktline.Packet.Flush) {
                break;
            }
            if (packet instanceof io.github.hrutishaa.smarthttp.pktline.Packet.Data data) {
                byte[] payload = data.payload();
                if (payload.length > 0 && payload[0] == 1) {
                    pack.write(payload, 1, payload.length - 1);
                }
            }
        }
        if (pack.size() == 0) {
            throw new AssertionError(WireText.annotate(response));
        }
        return pack.toByteArray();
    }

    private static ObjectId commitFile(Repository repo, String name, String contents, String message) throws Exception {
        ObjectId blob = repo.put("blob", contents.getBytes(StandardCharsets.UTF_8));
        java.util.Optional<ObjectId> parent = repo.resolveRef("HEAD");
        java.util.Optional<ObjectId> parentTree = java.util.Optional.empty();
        java.util.List<ObjectId> parents = new java.util.ArrayList<>();
        if (parent.isPresent()) {
            parents.add(parent.get());
            parentTree = java.util.Optional.of(GitObjects.parseCommit(repo.read(parent.get()).orElseThrow().content()).tree());
        }
        String component = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
        ObjectId tree = repo.buildTree(parentTree, java.util.Map.of(name, new TreeEntry("100644", component, blob)));
        Signature signature = Signature.parseIdentity("Hrutishaa Nanduti <hrutishaa@users.noreply.github.com>", 1_700_000_000L, "+0000");
        ObjectId commit = repo.writeCommit(tree, parents, signature, signature, message);
        repo.updateRef("refs/heads/main", commit);
        return commit;
    }
}
