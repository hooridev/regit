package dev.hoori.regit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.InteropTest.*;
import static org.junit.jupiter.api.Assertions.*;

class ReflogTest {
    @TempDir Path tmp;
    Path root;
    Repository repo;

    @BeforeEach void init() throws IOException {
        root = tmp.resolve("work");
        repo = Repository.init(root);
    }

    private String commit(Path at, String message) throws Exception {
        Files.writeString(at.resolve("note"), message);
        git(at, "add", "note");
        git(at, "commit", "-m", message);
        return git(at, "rev-parse", "HEAD");
    }

    private static void compare(Path root, String ref, List<ReflogEntry> entries) throws Exception {
        var nativeLog = git(root, "reflog", "show", "--format=%H%x09%gn%x09%ge%x09%gs%x00", ref).lines().toList();
        assertEquals(nativeLog.size(), entries.size());
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            assertEquals(i, entry.index());
            assertEquals(nativeLog.get(i), String.join("\t", entry.newId(), entry.actor().name(),
                    entry.actor().email(), entry.message()) + "\0");
        }
    }

    @Test void readHeadAndRecoverAnEarlierCommitById() throws Exception {
        assertTrue(repo.reflog().isEmpty());
        String first = commit(root, "one");
        String second = commit(root, "two");
        var entries = repo.reflog();
        compare(root, "HEAD", entries);
        assertEquals(first, entries.getFirst().oldId());
        assertEquals(second, entries.getFirst().newId());
        assertEquals(WHO, entries.getFirst().actor());
        assertEquals("0".repeat(40), entries.getLast().oldId());
        git(root, "switch", "--detach", first);
        compare(root, "HEAD", repo.reflog());
        var recovered = repo.createBranch("recovered", entries.getFirst().target());
        assertEquals(second, repo.resolve(recovered));
        assertEquals(first, repo.resolve("HEAD"));
        assertThrows(UnsupportedOperationException.class, entries::clear);
    }

    @Test void linkedHeadIsPrivateAndBranchLogsAreShared() throws Exception {
        String first = commit(root, "one");
        Path linked = tmp.resolve("linked");
        git(root, "worktree", "add", "-b", "feature", linked.toString());
        var other = Repository.open(linked);
        String second = commit(linked, "two");
        var feature = other.currentBranch();
        assertEquals(first, repo.reflog().getFirst().newId());
        assertEquals(second, other.reflog().getFirst().newId());
        compare(linked, "HEAD", other.reflog());
        assertEquals(repo.reflog(feature), other.reflog(feature));
        compare(root, "refs/heads/feature", repo.reflog(feature));
        git(root, "update-ref", "--create-reflog", "-m", "fetch test", "refs/remotes/origin/feature", second);
        var remote = repo.remoteBranch("origin", "feature");
        compare(root, remote.refName(), other.reflog(remote));
        var unrelated = Repository.init(tmp.resolve("unrelated"));
        assertThrows(IOException.class, () -> unrelated.reflog(feature));
        assertThrows(IOException.class, () -> unrelated.reflog(remote));
    }

    @Test void absentAndMalformedLogsAreDistinct() throws Exception {
        assertTrue(repo.reflog(repo.currentBranch()).isEmpty());
        Path log = Files.createDirectories(repo.gitDir().resolve("logs")).resolve("HEAD");
        Files.writeString(log, "incomplete\n");
        assertThrows(IOException.class, repo::reflog);
        assertEquals("incomplete\n", Files.readString(log));
    }
}
