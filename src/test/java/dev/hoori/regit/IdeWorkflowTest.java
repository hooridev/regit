package dev.hoori.regit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.InteropTest.*;
import static org.junit.jupiter.api.Assertions.*;

class IdeWorkflowTest {
    @TempDir Path root;
    Repository repo;

    @BeforeEach void init() throws IOException { repo = Repository.init(root).withAuthor(WHO); }

    private Commit commit(String path, String content) throws IOException {
        Files.writeString(root.resolve(path), content);
        repo.stage(path);
        return repo.commit("change " + path + "\n");
    }

    @Test void unstageAndRestoreSeparateHeadIndexAndWorkingCopy() throws Exception {
        Path dir = Files.createDirectory(root.resolve("dir"));
        Path file = Files.writeString(dir.resolve("a"), "first");
        repo.stage(file);
        repo.unstageAll();
        assertEquals(Set.of("dir/a"), repo.status().untracked());
        repo.stage(file);
        Commit first = repo.commit("first\n");
        Files.writeString(file, "second");
        Files.writeString(dir.resolve("new"), "keep");
        Files.writeString(root.resolve("other"), "other");
        repo.stageAll();
        Files.delete(file);
        byte[] index = Files.readAllBytes(repo.gitDir().resolve("index"));
        repo.restore(dir);
        assertEquals("second", Files.readString(file));
        repo.restoreFrom(first, "dir");
        assertEquals("first", Files.readString(file));
        assertFalse(Files.exists(dir.resolve("new")));
        assertArrayEquals(index, Files.readAllBytes(repo.gitDir().resolve("index")));
        repo.restore("dir/new");
        Files.writeString(file, "local");
        repo.unstage(dir);
        assertEquals("local", Files.readString(file));
        assertEquals(" M dir/a\nA  other\n?? dir/new", git(root, "status", "--porcelain", "-uall"));
        Files.delete(file);
        repo.stage("dir/a");
        repo.unstage("dir/a");
        assertFalse(Files.exists(file));
        repo.restore(file);
        assertEquals("first", Files.readString(file));
    }

    @Test void pathFailuresLeaveOtherFilesAndIndexIntact() throws Exception {
        Commit original = commit("a", "base");
        commit("b", "second");
        Files.writeString(root.resolve("b"), "working");
        Files.delete(root.resolve("a"));
        repo.stage("a");
        Files.writeString(root.resolve("a"), "untracked");
        byte[] index = Files.readAllBytes(repo.gitDir().resolve("index"));
        assertThrows(IOException.class, () -> repo.restoreFrom(original, "b", "a"));
        assertThrows(IOException.class, () -> repo.restore("b", "missing"));
        assertThrows(IOException.class, () -> repo.unstage("a", "missing"));
        assertThrows(IOException.class, () -> repo.unstage(new String[0]));
        assertThrows(IOException.class, () -> repo.restore("../outside"));
        assertEquals("working", Files.readString(root.resolve("b")));
        assertEquals("untracked", Files.readString(root.resolve("a")));
        assertArrayEquals(index, Files.readAllBytes(repo.gitDir().resolve("index")));
    }

    @Test void restoreFromDuringMergeLeavesStagesUntilExplicitUnstage() throws Exception {
        commit("f", "base\n");
        repo.checkoutNewBranch("topic");
        commit("f", "topic\n");
        repo.switchBranch("main");
        commit("f", "main\n");
        repo.merge("topic", MergeOptions.defaults().allowConflicts());
        String stages = git(root, "ls-files", "-u");
        assertFalse(stages.isEmpty());
        assertThrows(IOException.class, () -> repo.restore("f"));
        repo.restoreFrom("topic", "f");
        assertEquals("topic\n", Files.readString(root.resolve("f")));
        assertEquals(stages, git(root, "ls-files", "-u"));
        repo.unstage("f");
        assertEquals("", git(root, "ls-files", "-u"));
        assertEquals("main", git(root, "show", ":f"));
        assertEquals("topic\n", Files.readString(root.resolve("f")));
    }

    @Test void linkedWorktreeAndDirtyFileChecksAreLocalToTheOperation(@TempDir Path temp) throws Exception {
        commit("base", "base");
        var branch = repo.createBranch("linked");
        Path linked = temp.resolve("linked");
        var copy = repo.addWorktree(linked, branch);
        try {
            Commit change = commit("base", "next");
            Path file = Files.writeString(linked.resolve("base"), "edited");
            assertThrows(IOException.class, () -> copy.cherryPick(change, WHO));
            assertEquals("edited", Files.readString(file));
            copy.stage(file);
            copy.unstage(file);
            copy.restore(file);
            assertEquals("base", Files.readString(file));
            assertEquals("next", Files.readString(root.resolve("base")));
            copy.cherryPick(change, WHO);
            assertEquals("next", Files.readString(file));
        } finally {
            repo.removeWorktree(copy);
        }
    }

    @Test void pickAndRevertMatchNativeGitIncludingAttribution() throws Exception {
        commit("base", "a");
        repo.checkoutNewBranch("topic");
        Files.writeString(root.resolve("feature"), "yes");
        repo.stage("feature");
        Commit topic = repo.commit("feature\n\nbody\n", new Identity("Dev", "dev@example.org", WHO.when()));
        repo.switchBranch("main");
        commit("other", "other");
        repo.createBranch("comparison");
        Commit picked = repo.cherryPick(topic);
        assertEquals(topic.author(), picked.author());
        assertEquals(WHO, picked.committer());
        Commit reverted = repo.revert(picked.id());
        assertFalse(Files.exists(root.resolve("feature")));
        assertEquals("", git(root, "status", "--porcelain"));
        git(root, "switch", "comparison");
        git(root, "cherry-pick", topic.id());
        assertEquals(git(root, "rev-parse", "HEAD"), picked.id());
        git(root, "revert", "--no-edit", "HEAD");
        assertEquals(git(root, "rev-parse", "HEAD"), reverted.id());
    }

    @Test void conflictsAndStagedWorkDoNotMoveHeadOrWriteFiles() throws Exception {
        commit("f", "base\n");
        repo.checkoutNewBranch("topic");
        Commit topic = commit("f", "theirs\n");
        Commit other = commit("other", "new");
        repo.switchBranch("main");
        Commit ours = commit("f", "ours\n");
        var conflict = assertThrows(MergeConflict.class, () -> repo.cherryPick("topic~1"));
        assertEquals("f", conflict.path());
        assertThrows(MergeConflict.class, () -> repo.revert(topic));
        Files.writeString(root.resolve("stage"), "staged");
        repo.stage("stage");
        assertThrows(IOException.class, () -> repo.cherryPick(other));
        repo.unstage("stage");
        git(root, "add", "-N", "stage");
        assertThrows(IOException.class, () -> repo.cherryPick(other));
        assertEquals(ours.id(), repo.resolve("HEAD"));
        assertEquals("ours\n", Files.readString(root.resolve("f")));
        assertEquals(" A stage", git(root, "status", "--porcelain"));
        assertFalse(Files.exists(repo.gitDir().resolve("CHERRY_PICK_HEAD")));
    }

    @Test void mergeRequiresMainlineAndRootChangesWorkDetached() throws Exception {
        Commit first = commit("base", "base");
        repo.checkoutNewBranch("feature");
        commit("a", "a");
        repo.switchBranch("main");
        commit("b", "b");
        git(root, "merge", "--no-edit", "feature");
        CommitRef merge = CommitRef.of(repo.resolve("HEAD"));
        assertThrows(IOException.class, () -> repo.revert(merge));
        assertThrows(IOException.class, () -> repo.cherryPick(merge, 3, WHO));
        repo.createBranch("comparison");
        Commit reverted = repo.revert(merge, 1);
        assertFalse(Files.exists(root.resolve("a")));
        git(root, "switch", "comparison");
        git(root, "revert", "-m", "1", "--no-edit", "HEAD");
        assertEquals(git(root, "rev-parse", "HEAD"), reverted.id());
        repo.cherryPick(merge, 1);
        assertTrue(Files.exists(root.resolve("a")));
        git(root, "switch", "--detach", first.id());
        repo.revert(first);
        assertFalse(Files.exists(root.resolve("base")));
        repo.cherryPick(first);
        assertTrue(repo.isDetachedHead());
        assertEquals("base", Files.readString(root.resolve("base")));
    }
}
