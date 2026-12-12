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

    private Commit record(String text) throws IOException {
        Files.writeString(root.resolve("note"), text);
        repo.stage("note");
        return repo.commit(text + "\n", WHO);
    }

    @Test void commitAmendAndBranchSwitchProduceNativeLogRecords() throws Exception {
        Path nativeRoot = tmp.resolve("native");
        Repository.init(nativeRoot);
        repo = repo.withAuthor(WHO);
        assertEquals(commit(nativeRoot, "one"), record("one").id());
        git(nativeRoot, "checkout", "-b", "feature");
        var feature = repo.checkoutNewBranch("feature");
        assertEquals(commit(nativeRoot, "two"), record("two").id());
        git(nativeRoot, "commit", "--amend", "-m", "reworded");
        var amended = repo.amend("reworded\n");
        git(nativeRoot, "switch", "main");
        repo.switchBranch("main");
        for (String log : List.of("HEAD", "refs/heads/main", "refs/heads/feature")) {
            assertEquals(Files.readString(nativeRoot.resolve(".git/logs/" + log)),
                    Files.readString(repo.gitDir().resolve("logs/" + log)));
        }
        assertEquals(amended.id(), git(root, "rev-parse", "HEAD@{1}"));
        compare(root, "HEAD", repo.reflog());
        compare(root, "feature", repo.reflog(feature));
        var history = repo.reflog(feature);
        repo.checkoutDetached(amended);
        var detached = record("detached");
        assertEquals(detached.id(), repo.reflog().getFirst().newId());
        assertEquals(history, repo.reflog(feature));
        assertEquals(amended.id(), git(root, "rev-parse", "HEAD@{1}"));
        git(root, "fsck", "--strict");
    }

    @Test void logsUseTheCommitterAndKeepOnePhysicalLinePerUpdate() throws Exception {
        var author = new Identity("Other", "other@example.org", WHO.when().minusDays(1));
        Files.writeString(root.resolve("note"), "new\n");
        repo.stage("note");
        var first = repo.commit("a\t  subject\r\n\nbody\n", author, WHO);
        var entry = repo.reflog().getFirst();
        assertEquals(WHO, entry.actor());
        assertEquals("commit (initial): a subject", entry.message());
        assertEquals(first.id(), entry.newId());
        assertEquals("0".repeat(40), entry.oldId());
        assertEquals(List.of(entry), repo.reflog(repo.currentBranch()));
        assertThrows(IOException.class, () -> repo.commit("nothing staged\n", WHO));
        assertEquals(List.of(entry), repo.reflog());
        compare(root, "HEAD", repo.reflog());
    }

    @Test void linkedWorktreeRenameRetainsHistoryAndDeletionClearsTheLog() throws Exception {
        repo = repo.withAuthor(WHO);
        var base = record("base");
        Path path = tmp.resolve("linked");
        var linked = repo.addWorktreeNewBranch(path, "topic");
        var old = linked.currentBranch();
        Files.writeString(path.resolve("note"), "linked\n");
        var advanced = linked.commitAll("linked\n");
        var renamed = repo.renameBranch(old, "agent/new");
        assertEquals(base.id(), repo.reflog().getFirst().newId());
        assertEquals(advanced.id(), linked.reflog().getFirst().newId());
        assertEquals(advanced.id(), linked.reflog().getFirst().oldId());
        assertEquals(base.id(), repo.reflog(renamed).getLast().newId());
        assertTrue(repo.reflog(old).isEmpty());
        compare(path, "HEAD", linked.reflog());
        compare(root, "agent/new", repo.reflog(renamed));
        repo.removeWorktree(linked);
        repo.forceCreateBranch(renamed.name(), base);
        assertEquals(advanced.id(), repo.reflog(renamed).getFirst().oldId());
        repo.deleteBranch(renamed);
        assertTrue(repo.reflog(renamed).isEmpty());
        assertEquals(1, repo.reflog(repo.createBranch("agent")).size());
    }

    @Test void rejectedPublicationRestoresTheHeadLogAndLeavesTheRefAlone() throws Exception {
        var base = record("base");
        Path head = repo.gitDir().resolve("logs/HEAD");
        byte[] before = Files.readAllBytes(head);
        Path branch = repo.gitDir().resolve("logs/refs/heads/main");
        Files.move(branch, tmp.resolve("saved"));
        Files.createDirectory(branch);
        assertThrows(IOException.class, () -> record("next"));
        assertEquals(base.id(), repo.resolve("HEAD"));
        assertArrayEquals(before, Files.readAllBytes(head));
        Files.delete(branch);
        Files.move(tmp.resolve("saved"), branch);
        repo.commit("next\n", WHO);
        assertEquals(2, repo.reflog().size());
        assertEquals(repo.reflog(), repo.reflog(repo.currentBranch()));
    }

    @Test void loggingPolicyControlsCreationAndKeepsExistingLogsUpToDate() throws Exception {
        git(root, "config", "core.logAllRefUpdates", "false");
        var base = record("base");
        assertTrue(repo.reflog().isEmpty());
        assertTrue(repo.reflog(repo.currentBranch()).isEmpty());
        git(root, "config", "core.logAllRefUpdates", "true");
        record("second");
        git(root, "config", "core.logAllRefUpdates", "false");
        record("third");
        assertEquals(2, repo.reflog().size());
        assertEquals(base.id(), repo.reflog().getLast().oldId());
        assertEquals(repo.reflog(), repo.reflog(repo.currentBranch()));
        assertTrue(repo.reflog(repo.createBranch("other")).isEmpty());
    }

    @Test void remoteTrackingAndBareLogsObserveUpdatesAndPruning() throws Exception {
        repo = repo.withAuthor(WHO);
        Path server = tmp.resolve("central.git");
        Repository bare = Repository.initBare(server);
        var origin = repo.addRemote("origin", server);
        var first = record("first");
        repo.push(origin);
        assertTrue(bare.reflog(bare.currentBranch()).isEmpty());
        assertTrue(bare.reflog().isEmpty());
        var tracking = repo.remoteBranch("origin", "main");
        assertEquals(first.id(), repo.reflog(tracking).getFirst().newId());
        repo.fetch(origin);
        assertEquals(1, repo.reflog(tracking).size());
        git(server, "config", "core.logAllRefUpdates", "true");
        var second = record("second");
        repo.push(origin);
        assertEquals(first.id(), bare.reflog(bare.currentBranch()).getFirst().oldId());
        assertEquals(bare.reflog(bare.currentBranch()), bare.reflog());
        compare(server, "HEAD", bare.reflog());
        assertEquals(second.id(), repo.reflog(tracking).getFirst().newId());
        compare(root, "origin/main", repo.reflog(tracking));
        var clone = Repository.cloneFrom(server, tmp.resolve("clone"));
        assertEquals(second.id(), clone.reflog().getFirst().newId());
        assertEquals(clone.reflog(), clone.reflog(clone.currentBranch()));
        bare.createBranch("extra");
        repo.fetch(origin);
        var extra = repo.remoteBranch("origin", "extra");
        assertEquals(second.id(), repo.reflog(extra).getFirst().newId());
        bare.deleteBranch("extra");
        repo.fetch(origin, FetchOptions.defaults().prune());
        assertTrue(repo.reflog(extra).isEmpty());
    }

    @Test void newWorktreeAndBranchFailTogetherWhenTheLogOrCheckoutIsBlocked() throws Exception {
        record("base");
        Path linked = tmp.resolve("linked");
        Path log = repo.gitDir().resolve("logs/refs/heads/topic");
        Files.createDirectories(log);
        Files.writeString(log.resolve("child"), "keep");
        assertThrows(IOException.class, () -> repo.addWorktreeNewBranch(linked, "topic"));
        assertFalse(Files.exists(linked));
        assertEquals("keep", Files.readString(log.resolve("child")));
        Files.createDirectory(linked);
        assertThrows(IOException.class, () -> repo.addWorktreeNewBranch(linked, "other"));
        assertFalse(Files.exists(log.resolveSibling("other")));
        assertEquals(Set.of("main"), repo.branches());
    }

    @Test void lockedLinkedHeadPreventsMovingEitherBranchOrItsLog() throws Exception {
        record("base");
        var linked = repo.addWorktreeNewBranch(tmp.resolve("linked"), "topic");
        var topic = linked.currentBranch();
        var before = repo.reflog(topic);
        var head = linked.reflog();
        Path lock = Files.createFile(linked.gitDir().resolve("HEAD.lock"));
        assertThrows(IOException.class, () -> repo.renameBranch(topic, "renamed"));
        assertEquals(before, repo.reflog(topic));
        assertEquals(head, linked.reflog());
        assertEquals(Set.of("main", "topic"), repo.branches());
        assertFalse(Files.exists(repo.gitDir().resolve("logs/refs/heads/renamed")));
        Files.delete(lock);
        assertEquals(repo.renameBranch(topic, "renamed"), linked.currentBranch());
    }

    @Test void branchUpdatesPickUpConfiguredIdentityUnlessOverridden() throws Exception {
        record("base");
        git(root, "config", "user.name", "Operator");
        git(root, "config", "user.email", "operator@example.org");
        var actor = repo.reflog(repo.createBranch("configured")).getFirst().actor();
        assertEquals("Operator", actor.name());
        assertEquals("operator@example.org", actor.email());
        var override = repo.withAuthor(WHO).createBranch("explicit");
        assertEquals(WHO, repo.reflog(override).getFirst().actor());
    }

    @Test void mergingAndReplayingCommitsAdvanceBothLogsOnlyOnPublication() throws Exception {
        repo = repo.withAuthor(WHO);
        var base = record("base");
        var topic = repo.checkoutNewBranch("topic");
        var next = record("next");
        repo.switchBranch("main");
        repo.merge(topic);
        var main = repo.currentBranch();
        assertEquals(base.id(), repo.reflog(main).getFirst().oldId());
        assertEquals(next.id(), repo.reflog(main).getFirst().newId());
        var before = repo.reflog();
        repo.merge(topic);
        assertEquals(before, repo.reflog());
        var reverted = repo.revert(next);
        var picked = repo.cherryPick(next);
        assertEquals(reverted.id(), repo.reflog(main).getFirst().oldId());
        assertEquals(picked.id(), repo.reflog(main).getFirst().newId());
        assertEquals(repo.reflog(main).getFirst(), repo.reflog().getFirst());
        compare(root, "HEAD", repo.reflog());
        compare(root, "main", repo.reflog(main));
    }
}
