package io.github.hrutishaa.smarthttp.http;

import io.github.hrutishaa.smarthttp.model.ObjectId;
import io.github.hrutishaa.smarthttp.store.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitCliTest {
    @TempDir
    Path root;

    @Test
    @EnabledIf("gitAvailable")
    void gitCloneV1AndV2AndPush() throws Exception {
        Repository origin = Repository.init(root.resolve("demo.git"));
        ObjectId commit;
        try (SmartHttpServer server = SmartHttpServer.start(root, "127.0.0.1", 0, true)) {
            String remote = "http://127.0.0.1:" + server.port() + "/demo.git";
            Repository local = Repository.init(root.resolve("author.git"));
            commit = commitViaGit(local, "README.md", "hello smart http\n", "explain the wire");
            // The learning client pushes; git then clones both protocol versions.
            var pushed = new SmartHttpClient().push(java.net.URI.create(remote), local);
            assertTrue(pushed.report().ok(), pushed.report() + " " + server.recentErrors());

            Path v1 = root.resolve("clone-v1");
            git(null, "-c", "protocol.version=1", "clone", remote, v1.toString());
            assertEquals("hello smart http\n", Files.readString(v1.resolve("README.md")), server.recentErrors().toString());
            assertEquals(commit.hex(), git(v1, "rev-parse", "HEAD").trim());

            Path v2 = root.resolve("clone-v2");
            git(null, "-c", "protocol.version=2", "clone", remote, v2.toString());
            assertEquals("hello smart http\n", Files.readString(v2.resolve("README.md")), server.recentErrors().toString());

            Files.writeString(v2.resolve("notes.txt"), "from git\n");
            git(v2, "add", "notes.txt");
            git(v2, "commit", "-m", "notes");
            String tip = git(v2, "rev-parse", "HEAD").trim();
            CommandResult pushedByGit = gitAllowFailure(v2, "-c", "protocol.version=2", "push", remote, "HEAD:refs/heads/main");
            assertEquals(0, pushedByGit.code, pushedByGit.output + server.recentErrors());
            assertEquals(tip, origin.resolveRef("refs/heads/main").orElseThrow().hex());
            GitObjectCheck.looseObjectIsReadableByGit(origin.gitDir(), origin.resolveRef("refs/heads/main").orElseThrow());

            Path forced = root.resolve("forced");
            git(null, "-c", "protocol.version=2", "clone", remote, forced.toString());
            git(forced, "reset", "--hard", "HEAD~1");
            Files.writeString(forced.resolve("other.txt"), "side\n");
            git(forced, "add", "other.txt");
            git(forced, "commit", "-m", "side history");
            CommandResult rejected = gitAllowFailure(forced, "push", "--force", remote, "HEAD:refs/heads/main");
            assertTrue(rejected.code != 0, rejected.output);
            assertTrue(rejected.output.contains("non-fast-forward") || rejected.output.contains("rejected"), rejected.output);
            assertEquals(tip, origin.resolveRef("refs/heads/main").orElseThrow().hex());
        }
    }

    static boolean gitAvailable() {
        try {
            return new ProcessBuilder("git", "--version").start().waitFor(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }

    private ObjectId commitViaGit(Repository repo, String name, String contents, String message) throws Exception {
        // Objects are written by this repository, then checked with git cat-file.
        java.nio.file.Files.writeString(root.resolve(name), contents);
        // Store through the Java repository directly so the test does not depend on a work tree.
        ObjectId blob = repo.put("blob", contents.getBytes(StandardCharsets.UTF_8));
        ObjectId tree = repo.writeTree(List.of(new io.github.hrutishaa.smarthttp.model.TreeEntry("100644", name, blob)));
        var signature = io.github.hrutishaa.smarthttp.model.Signature.parseIdentity(
                "Hrutishaa Nanduti <hrutishaa@users.noreply.github.com>", 1_700_000_000L, "+0000");
        ObjectId commit = repo.writeCommit(tree, List.of(), signature, signature, message);
        repo.updateRef("refs/heads/main", commit);
        GitObjectCheck.looseObjectIsReadableByGit(repo.gitDir(), commit);
        return commit;
    }

    private static String git(Path dir, String... args) throws Exception {
        CommandResult result = gitAllowFailure(dir, args);
        if (result.code != 0) {
            throw new AssertionError("git " + String.join(" ", args) + " failed (" + result.code + ")\n" + result.output);
        }
        return result.output;
    }

    private static CommandResult gitAllowFailure(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        if (dir != null) {
            command.add("-C");
            command.add(dir.toString());
        }
        command.add("-c");
        command.add("user.name=Hrutishaa Nanduti");
        command.add("-c");
        command.add("user.email=hrutishaa@users.noreply.github.com");
        command.add("-c");
        command.add("init.defaultBranch=main");
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = builder.start();
        String output = read(process.getInputStream());
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("git timed out\n" + output);
        }
        return new CommandResult(process.exitValue(), output);
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        in.transferTo(out);
        return out.toString(StandardCharsets.UTF_8);
    }

    private record CommandResult(int code, String output) {
    }

    static final class GitObjectCheck {
        static void looseObjectIsReadableByGit(Path gitDir, ObjectId id) throws Exception {
            Process process = new ProcessBuilder("git", "--git-dir", gitDir.toString(), "cat-file", "-t", id.hex())
                    .redirectErrorStream(true).start();
            String output = read(process.getInputStream());
            int code = process.waitFor();
            assertEquals(0, code, output);
            assertEquals("commit", output.trim(), output);
        }
    }
}
