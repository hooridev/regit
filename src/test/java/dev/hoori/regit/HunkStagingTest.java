package dev.hoori.regit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.InteropTest.*;
import static org.junit.jupiter.api.Assertions.*;

class HunkStagingTest {
    @TempDir Path tmp;
    Path root, file, index;
    Repository repo;

    @BeforeEach void init() throws IOException {
        root = tmp.resolve("work");
        repo = Repository.init(root).withAuthor(WHO);
        file = root.resolve("note");
        index = repo.gitDir().resolve("index");
    }

    private Commit seed(String text) throws IOException {
        Files.writeString(file, text);
        repo.stage(file);
        return repo.commit("seed\n");
    }

    private FileDiff unstaged() throws IOException { return repo.diff().files().getFirst(); }
    private FileDiff staged() throws IOException { return repo.diffStaged().files().getFirst(); }

    /** Apply just the selected patch to a copy of the current index with native Git. */
    private String expectedTree(FileDiff diff, boolean reverse, DiffHunk... hunks) throws Exception {
        Path expected = tmp.resolve("expected-index");
        Files.copy(index, expected, StandardCopyOption.REPLACE_EXISTING);
        var env = Map.of("GIT_INDEX_FILE", expected.toString());
        String patch = diff.formatPatch();
        var body = new StringBuilder(patch.substring(0, patch.indexOf("@@ ")));
        for (DiffHunk hunk : hunks) body.append(hunk.format());
        Path selected = Files.writeString(tmp.resolve("selection.patch"), body);
        if (reverse) git(root, env, "apply", "--cached", "-R", selected.toString());
        else git(root, env, "apply", "--cached", selected.toString());
        return git(root, env, "write-tree");
    }

    @Test void stageAndUnstageDisjointHunksMatchNativeGitWithoutTouchingLocalEdits() throws Exception {
        String base = "start\n" + "first gap\n".repeat(12) + "middle\n" + "second gap\n".repeat(12) + "end\n";
        seed(base);
        String prior = base.replace("middle", "already staged");
        Files.writeString(file, prior);
        repo.stage(file);
        String local = "new\n" + prior.replace("already staged", "local").replace("end\n", "last");
        Files.writeString(file, local);
        FileDiff changes = unstaged();
        assertEquals(3, changes.hunks().size());
        var first = changes.hunks().getFirst();
        var last = changes.hunks().getLast();
        String expected = expectedTree(changes, false, first, last);
        repo.stage(changes, last, first);
        assertEquals(expected, git(root, "write-tree"));
        assertEquals(local, Files.readString(file));
        assertEquals("new\n" + prior.replace("end\n", "last"), repo.showText(":note"));

        FileDiff cached = staged();
        Files.writeString(file, "later edit\n");
        expected = expectedTree(cached, true, cached.hunks().getFirst(), cached.hunks().getLast());
        repo.unstage(cached, cached.hunks().getLast(), cached.hunks().getFirst());
        assertEquals(expected, git(root, "write-tree"));
        assertEquals(prior, repo.showText(":note"));
        assertEquals("later edit\n", Files.readString(file));
        assertEquals("MM note", git(root, "status", "--porcelain"));
    }

    @Test void zeroContextPreservesCrlfUtf8EmptyRangesAndMissingFinalNewline() throws Exception {
        seed("a\r\nb\r\nc\r\nd\r\n");
        String modified = "ä\r\na\r\nc\r\nd\r\n尾";
        Files.writeString(file, modified);
        var options = DiffOptions.defaults().contextLines(0);
        var diff = repo.diff(options).files().getFirst();
        assertEquals(3, diff.hunks().size());
        repo.stage(diff, diff.hunks().get(1), diff.hunks().getLast());
        assertEquals("a\r\nc\r\nd\r\n尾", repo.showText(":note"));
        var cached = repo.diffStaged(options).files().getFirst();
        repo.unstage(cached, cached.hunks().getFirst());
        assertEquals("a\r\nb\r\nc\r\nd\r\n尾", repo.showText(":note"));
        var remaining = repo.diff(options).files().getFirst();
        repo.stage(remaining, remaining.hunks().getFirst());
        assertEquals("ä\r\na\r\nb\r\nc\r\nd\r\n尾", repo.showText(":note"));
        assertEquals(modified, Files.readString(file));
    }

    @Test void staleIndexWorktreeOrHeadAndInvalidSelectionsDoNotPublish() throws Exception {
        seed("original\n" + "gap\n".repeat(10) + "old\n");
        String text = "change\n" + "gap\n".repeat(10) + "new\n";
        Files.writeString(file, text);
        var diff = unstaged();
        var selected = diff.hunks().getFirst();
        byte[] before = Files.readAllBytes(index);
        assertThrows(IllegalArgumentException.class, () -> repo.stage(diff));
        assertThrows(IllegalArgumentException.class, () -> repo.stage(diff, selected, selected));
        Files.writeString(file, text.replace("new", "edited elsewhere"));
        assertThrows(IOException.class, () -> repo.stage(diff, selected));
        assertArrayEquals(before, Files.readAllBytes(index));
        repo.stage(file);
        var cached = staged();
        Files.writeString(file, text);
        before = Files.readAllBytes(index);
        assertThrows(IOException.class, () -> repo.stage(diff, selected));
        assertThrows(IllegalArgumentException.class, () -> repo.stage(unstaged(), selected));
        assertArrayEquals(before, Files.readAllBytes(index));
        repo.commit("now HEAD has changed\n");
        before = Files.readAllBytes(index);
        assertThrows(IOException.class, () -> repo.unstage(cached, cached.hunks().getFirst()));
        assertArrayEquals(before, Files.readAllBytes(index));
        assertEquals(text, Files.readString(file));
    }

    @Test void intentToAddAndDeletionUseWholeFileHunks() throws Exception {
        Files.writeString(file, "new file\n");
        repo.stageIntentToAdd(file);
        var addition = unstaged();
        repo.stage(addition, addition.hunks().getFirst());
        assertEquals("new file\n", repo.showText(":note"));
        var added = staged();
        repo.unstage(added, added.hunks().getFirst());
        assertEquals("?? note", git(root, "status", "--porcelain"));
        repo.stage(file);
        repo.commit("seed\n");
        Files.delete(file);
        var deletion = unstaged();
        repo.stage(deletion, deletion.hunks().getFirst());
        assertEquals("D  note", git(root, "status", "--porcelain"));
        var deleted = staged();
        repo.unstage(deleted, deleted.hunks().getFirst());
        assertEquals(" D note", git(root, "status", "--porcelain"));
        assertFalse(Files.exists(file));
    }

    @Test void linkedCheckoutUsesItsOwnIndexAndRespectsVetoAndIndexLock() throws Exception {
        seed("base\n");
        Path linked = tmp.resolve("linked");
        var copy = repo.addWorktree(linked, repo.createBranch("topic"));
        Files.writeString(linked.resolve("note"), "changed\n");
        var diff = copy.diff().files().getFirst();
        var hunk = diff.hunks().getFirst();
        var events = new ArrayList<Lifecycle.Operation>();
        var guarded = copy.withLifecycle(new Lifecycle() {
            @Override public void before(Event event) throws IOException {
                assertEquals("note", event.target());
                if (event.operation() == Operation.UNSTAGE) throw new IOException("veto");
            }
            @Override public void after(Event event) { events.add(event.operation()); }
        });
        Path lock = Files.createFile(copy.gitDir().resolve("index.lock"));
        assertThrows(IOException.class, () -> guarded.stage(diff, hunk));
        Files.delete(lock);
        guarded.stage(diff, hunk);
        var cached = copy.diffStaged().files().getFirst();
        assertThrows(IOException.class, () -> guarded.unstage(cached, cached.hunks().getFirst()));
        assertEquals(List.of(Lifecycle.Operation.STAGE), events);
        assertEquals("changed\n", copy.showText(":note"));
        assertEquals("base\n", repo.showText(":note"));
    }

    @Test void newlyConflictedIndexAndFileDirectoryCollisionsAreLeftAlone() throws Exception {
        seed("base\n");
        Files.writeString(file, "change\n");
        var pending = unstaged();
        git(root, "checkout", "-b", "other");
        git(root, "commit", "-am", "other");
        git(root, "switch", "main");
        Files.writeString(file, "main\n");
        repo.commitAll("main\n");
        repo.merge("other", MergeOptions.defaults().allowConflicts());
        byte[] conflict = Files.readAllBytes(index);
        assertThrows(IOException.class, () -> repo.stage(pending, pending.hunks().getFirst()));
        assertArrayEquals(conflict, Files.readAllBytes(index));
        repo.abortMerge();
        Files.delete(file);
        repo.stage(file);
        var deleted = staged();
        Files.createDirectory(file);
        Files.writeString(file.resolve("child"), "keep");
        repo.stage(file);
        byte[] replacement = Files.readAllBytes(index);
        assertThrows(IOException.class, () -> repo.unstage(deleted, deleted.hunks().getFirst()));
        assertArrayEquals(replacement, Files.readAllBytes(index));
    }

    @Test void refuseBinaryLossyTextAndSymlinksAndKeepExecutableBitSeparate() throws Exception {
        seed("before\n");
        byte[] before = Files.readAllBytes(index);
        Files.write(file, new byte[]{1, 0, 3});
        var binary = unstaged();
        assertThrows(IOException.class, () -> repo.stage(binary));
        Files.write(file, new byte[]{(byte) 0xff, 10});
        var invalid = unstaged();
        assertThrows(IOException.class, () -> repo.stage(invalid, invalid.hunks().getFirst()));
        Files.writeString(file, "after\n");
        var diff = unstaged();
        Files.move(file, tmp.resolve("outside"));
        Files.createSymbolicLink(file, tmp.resolve("outside"));
        assertThrows(IOException.class, () -> repo.stage(diff, diff.hunks().getFirst()));
        assertArrayEquals(before, Files.readAllBytes(index));
        Files.delete(file);
        Files.move(tmp.resolve("outside"), file);
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            assertThrows(IOException.class, () -> repo.stage(diff, diff.hunks().getFirst()));
            var executable = unstaged();
            repo.stage(executable, executable.hunks().getFirst());
            assertTrue(git(root, "ls-files", "-s").startsWith("100644 "));
            assertTrue(Files.isExecutable(file));
        }
    }
}
