package dev.hoori.regit;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import static dev.hoori.regit.GitFiles.Lock;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Append under the corresponding ref locks, before publication releases them. */
final class Reflogs {
    private static final String ZERO = "0".repeat(40);
    private final Layout layout;
    private final boolean create;
    private Identity actor;

    Reflogs(Layout layout, Identity actor) throws IOException {
        this.layout = layout;
        this.actor = actor;
        create = GitConfig.logAllRefUpdates(layout);
    }

    /** An attached commit advances the branch and this worktree's HEAD together. */
    static void advance(Layout layout, Lock head, Lock ref, String old, String tip, Identity actor, String message)
            throws IOException {
        var logs = new Reflogs(layout, actor);
        logs.head(old, tip, message, () -> {
            if (ref == null) head.publish(tip + "\n");
            else logs.ref(ref, old, tip, message);
        });
    }

    void head(String old, String tip, String message, WorkingTree.Publish publish) throws IOException {
        head(layout.head(), old, tip, message, publish);
    }

    void head(Path head, String old, String tip, String message, WorkingTree.Publish publish) throws IOException {
        // Changing the symbolic target matters even when both branches point at the same commit.
        try (var entry = prepare(head.resolveSibling("logs/HEAD"), old, tip, message)) {
            entry.publish(publish);
        }
    }

    /** A push into a bare repository can also advance its symbolic HEAD. */
    void receive(Lock ref, String old, String tip) throws IOException {
        if (tip.equals(old)) return;
        if (layout.root() == null && (create || Files.exists(layout.admin().resolve("logs/HEAD")))) {
            try (var head = new Lock(layout.head())) {
                var branch = layout.currentBranchOptional();
                if (branch.isPresent() && layout.ref(branch.get()).equals(ref.target())) {
                    head(old, tip, "push", () -> ref(ref, old, tip, "push"));
                    return;
                }
            }
        }
        ref(ref, old, tip, "push");
    }

    void ref(Lock ref, String old, String tip, String message) throws IOException {
        if (tip.equals(old)) return;
        try (var entry = prepareRef(ref, old, tip, message)) {
            entry.publish(() -> ref.publish(tip + "\n"));
        }
    }

    Pending prepareRef(Lock ref, String old, String tip, String message) throws IOException {
        Path log = path(layout, ref.target());
        if (old == null && Files.isDirectory(log, NOFOLLOW_LINKS)) Branches.clearEmptyRefDir(log);
        return prepare(log, old, tip, message);
    }

    void rename(Lock oldRef, Lock newRef, String tip, String message) throws IOException {
        Path old = path(layout, oldRef.target());
        Path next = path(layout, newRef.target());
        Branches.clearEmptyRefDir(next);
        boolean moved = Files.isRegularFile(old, NOFOLLOW_LINKS);
        if (moved) {
            Files.createDirectories(next.getParent());
            Files.move(old, next);
        }
        try (var entry = prepare(next, tip, tip, message)) {
            entry.publish(() -> newRef.publish(tip + "\n"));
        } catch (IOException | RuntimeException failure) {
            if (moved) {
                try { Files.move(next, old); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }

    static Path path(Layout layout, Path ref) {
        return layout.common().resolve("logs").resolve(layout.common().relativize(ref));
    }

    static String label(CommitRef target) {
        return target instanceof Commit commit ? commit.id() : target.toString();
    }

    private Pending prepare(Path file, String old, String tip, String message) throws IOException {
        boolean exists = !Files.notExists(file, NOFOLLOW_LINKS);
        if (!create && !exists) return new Pending(null, 0);
        if (exists && !Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Invalid reflog: " + file);
        if (actor == null) {
            try {
                actor = GitConfig.identity(layout, System.getenv()).orElseGet(() -> Identity.now("regit", "regit@localhost"));
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid reflog identity", invalid);
            }
        }
        String subject = message.lines().findFirst().orElse("").replaceAll("[\\s\\x00]+", " ").strip();
        String entry = (old == null ? ZERO : old) + " " + tip + " " + actor.header() + "\t" + subject + "\n";
        if (!exists) Files.createDirectories(file.getParent());
        var pending = new Pending(file, exists ? Files.size(file) : -1);
        try {
            Files.writeString(file, entry, APPEND, exists ? WRITE : CREATE_NEW, NOFOLLOW_LINKS);
            return pending;
        } catch (FileAlreadyExistsException collision) {
            throw collision;
        } catch (IOException failure) {
            try { pending.close(); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** While the caller still owns the ref lock, a failed publication can undo just this append. */
    static final class Pending implements AutoCloseable {
        private Path file;
        private final long size;

        private Pending(Path file, long size) {
            this.file = file;
            this.size = size;
        }

        void publish(WorkingTree.Publish action) throws IOException {
            action.run();
            file = null;
        }

        @Override public void close() throws IOException {
            if (file == null) return;
            if (size < 0) Files.deleteIfExists(file);
            else try (var channel = FileChannel.open(file, WRITE, NOFOLLOW_LINKS)) {
                channel.truncate(size);
            }
        }
    }
}
