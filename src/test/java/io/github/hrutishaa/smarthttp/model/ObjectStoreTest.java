package io.github.hrutishaa.smarthttp.model;

import io.github.hrutishaa.smarthttp.store.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObjectStoreTest {
    @Test
    void knownSha1Vectors() {
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", GitObjects.id("blob", new byte[0]).hex());
        assertEquals("4b825dc642cb6eb9a060e54bf8d69288fbee4904", GitObjects.id("tree", new byte[0]).hex());
        assertEquals("c62573ae6fcfd40ce4d0441103f406069ef2dae9",
                GitObjects.id("blob", "hello smart http\n".getBytes(StandardCharsets.UTF_8)).hex());
    }

    @Test
    void sampleCommitMatchesTheWalkthrough(@TempDir Path dir) throws Exception {
        Repository repo = Repository.init(dir);
        ObjectId blob = repo.put("blob", "hello smart http\n".getBytes(StandardCharsets.UTF_8));
        ObjectId tree = repo.writeTree(List.of(new TreeEntry("100644", "README.md", blob)));
        Signature signature = Signature.parseIdentity(
                "Hrutishaa Nanduti <hrutishaa@users.noreply.github.com>", 1_700_000_000L, "+0000");
        ObjectId commit = repo.writeCommit(tree, List.of(), signature, signature, "explain the wire");
        assertEquals("8015943c37efa458d07eb7b8abfcc102b7bd8769", tree.hex());
        assertEquals("fdee9c440381fdb910ccea3ec5d20cc951c98653", commit.hex());
        GitObject reread = repo.read(commit).orElseThrow();
        assertEquals("commit", reread.type());
        CommitData parsed = GitObjects.parseCommit(reread.content());
        assertEquals(tree, parsed.tree());
        assertTrue(parsed.parents().isEmpty());
        assertTrue(repo.isAncestor(commit, commit));
    }

    @Test
    void treeSortTreatsDirectoriesAsHavingATrailingSlash(@TempDir Path dir) throws Exception {
        Repository repo = Repository.init(dir);
        ObjectId blob = repo.put("blob", "x".getBytes(StandardCharsets.UTF_8));
        ObjectId nested = repo.writeTree(List.of(new TreeEntry("100644", "file", blob)));
        byte[] formatted = GitObjects.formatTree(List.of(
                new TreeEntry("100644", "foo-bar", blob),
                new TreeEntry("40000", "foo", nested)));
        List<TreeEntry> parsed = GitObjects.parseTree(formatted);
        assertEquals("foo-bar", parsed.get(0).name());
        assertEquals("foo", parsed.get(1).name());
        assertTrue(parsed.get(1).isTree());
    }

    @Test
    void secondCommitKeepsUntouchedFiles(@TempDir Path dir) throws Exception {
        Repository repo = Repository.init(dir);
        ObjectId readme = repo.put("blob", "readme".getBytes(StandardCharsets.UTF_8));
        ObjectId firstTree = repo.buildTree(java.util.Optional.empty(),
                java.util.Map.of("README.md", new TreeEntry("100644", "README.md", readme)));
        Signature signature = Signature.parseIdentity("A <a@example.com>", 10, "+0000");
        ObjectId first = repo.writeCommit(firstTree, List.of(), signature, signature, "one");
        repo.updateRef("refs/heads/main", first);
        ObjectId extra = repo.put("blob", "extra".getBytes(StandardCharsets.UTF_8));
        ObjectId secondTree = repo.buildTree(java.util.Optional.of(firstTree),
                java.util.Map.of("src/App.java", new TreeEntry("100644", "App.java", extra)));
        List<TreeEntry> root = GitObjects.parseTree(repo.read(secondTree).orElseThrow().content());
        assertEquals(List.of("README.md", "src"), root.stream().map(TreeEntry::name).toList());
        ObjectId second = repo.writeCommit(secondTree, List.of(first), signature, signature, "two");
        assertTrue(repo.isAncestor(first, second));
        assertFalse(repo.isAncestor(second, first));
    }

    @Test
    void refNamesRejectPathEscape() {
        assertTrue(RefName.isValid("refs/heads/main"));
        assertFalse(RefName.isValid("refs/heads/../config"));
        assertFalse(RefName.isValid("HEAD"));
        assertFalse(RefName.isValid("refs/heads/foo.lock"));
        assertFalse(RefName.isValid("refs/heads/a@{1}"));
    }
}
