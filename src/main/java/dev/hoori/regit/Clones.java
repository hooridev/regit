package dev.hoori.regit;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.GitFiles.Lock;

/** Build private metadata first. Publish .git only after the working files and index are ready. */
final class Clones {
    private Clones() {}

    static Repository cloneFrom(String source, Path destination, String branch, FetchOptions options) throws IOException {
        Objects.requireNonNull(options);
        if (source.isBlank()) throw new IOException("Missing clone source");
        if (branch != null) GitFiles.branch(branch);
        if (!source.contains("://") && !source.startsWith("file:") && !SshRemote.matches(source))
            source = Path.of(source).toAbsolutePath().normalize().toString();
        Path root = destination.toAbsolutePath().normalize();
        boolean created = false;
        try {
            if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(root.getParent());
                Files.createDirectory(root);
                created = true;
            } else {
                if (Files.isSymbolicLink(root)) throw new IOException("Clone destination is a symbolic link");
                try (var contents = Files.list(root)) {
                    if (contents.findAny().isPresent()) throw new IOException("Clone destination must be empty");
                }
            }
            Path staging = Files.createTempDirectory(root, ".regit-clone-");
            try {
                Path admin = Layout.init(staging, "main", false).admin();
                var layout = new Layout(root, admin, admin);
                var db = new ObjectsDb(layout.common());
                GitConfig.addRemote(layout, "origin", source);
                var origin = new Remote(layout, "origin", source);
                var fetched = Remotes.fetch(layout, db, origin, options, true, null);
                var files = configure(layout, db, fetched, branch);
                try (var index = new Lock(layout.index())) {
                    new WorkingTree(root, db).checkout(Map.of(), files, Map.of(), written -> {
                        index.publish(Index.encode(layout, db, files, written));
                        Files.move(layout.common(), root.resolve(".git"));
                    });
                }
            } finally {
                try (var paths = Files.walk(staging)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        } catch (IOException | RuntimeException failure) {
            if (created) {
                try { Files.delete(root); } // Only remove an empty directory we created.
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        return Repository.open(root);
    }

    private static Map<String, Entry> configure(Layout layout, ObjectsDb db, Remotes.Fetch fetched, String branch)
            throws IOException {
        String advertised = fetched.defaultBranch();
        var heads = fetched.heads();
        if (advertised != null && heads.containsKey(advertised)) {
            try (var ref = new Lock(layout.common().resolve("refs/remotes/origin/HEAD"))) {
                ref.publish("ref: refs/remotes/origin/" + advertised + "\n");
            }
        }
        if (branch == null) {
            branch = advertised;
            if (branch == null && heads.isEmpty()) branch = "main";
            if (branch == null || !heads.isEmpty() && !heads.containsKey(branch))
                throw new IOException("No remote default branch. Specify a branch to clone");
        } else if (!heads.containsKey(branch)) throw new IOException("Missing remote branch: " + branch);
        Files.writeString(layout.head(), "ref: refs/heads/" + branch + "\n");
        GitConfig.setUpstream(layout, branch, "origin", branch);
        if (heads.isEmpty()) return Map.of();
        String tip = heads.get(branch);
        try (var head = new Lock(layout.head()); var ref = new Lock(layout.ref(branch))) {
            Reflogs.advance(layout, head, ref, null, tip, null, "clone");
        }
        return new Trees(db).flatten(Revision.parse(db.read(tip, "commit")).tree());
    }
}
