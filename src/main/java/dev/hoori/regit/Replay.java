package dev.hoori.regit;

import java.io.IOException;
import java.util.*;
import static dev.hoori.regit.GitFiles.Lock;

/** Apply one commit's change, forward or backward, to the current HEAD. */
final class Replay {
    private Replay() {}

    static Commit apply(Layout layout, ObjectsDb db, Trees trees, ContentMerge strategy, CommitRef target,
                        int mainline, Identity who, boolean revert) throws IOException {
        if (layout.root() == null) throw new IOException("Operation requires a worktree");
        var revisions = new Revisions(layout, db);
        try (var head = new Lock(layout.head())) {
            var branch = layout.currentBranchOptional();
            try (var ref = branch.isPresent() ? new Lock(layout.ref(branch.get())) : null) {
                String old = revisions.resolveHeadOptional();
                if (old == null && revert) throw new IOException("Cannot revert on an unborn branch");
                String id = revisions.resolveCommit(target);
                Revision original = Revision.parse(db.read(id, "commit"));
                var parents = original.parents();
                if (mainline == 0 && parents.size() > 1) throw new IOException("Merge commit requires a mainline parent");
                if (mainline < 0 || mainline > parents.size()) throw new IOException("Invalid mainline parent: " + mainline);
                String parent = parents.isEmpty() ? null : parents.get(Math.max(1, mainline) - 1);
                var before = files(db, trees, parent);
                var after = trees.flatten(original.tree());
                var ours = files(db, trees, old);
                var merged = new ThreeWay(db, strategy).merge(revert ? after : before, ours, revert ? before : after);
                if (merged.equals(ours)) throw new IOException("Change would produce an empty commit");

                String message = revert ? revertMessage(original.toCommit(id), parent) : original.message();
                var result = new Revision(trees.write(merged), old == null ? List.of() : List.of(old),
                        revert ? who.header() : original.author(), message);
                String tip = result.write(db, who);
                Commit commit = Revision.parse(db.read(tip, "commit")).toCommit(tip);
                new WorkingTree(layout.root(), db).checkoutIndex(layout, ours, new ThreeWay.Outcome(merged, Map.of()),
                        false, () -> Reflogs.advance(layout, head, ref, old, tip, who,
                                (revert ? "revert: " : "cherry-pick: ") + commit.subject()));
                return commit;
            }
        }
    }

    private static Map<String, Entry> files(ObjectsDb db, Trees trees, String id) throws IOException {
        return id == null ? Map.of() : trees.flatten(Revision.parse(db.read(id, "commit")).tree());
    }

    private static String revertMessage(Commit commit, String parent) {
        String subject = commit.subject();
        String title = subject.startsWith("Revert \"") && subject.endsWith("\"")
                ? "Reapply " + subject.substring(7) : "Revert \"" + subject + "\"";
        return title + "\n\nThis reverts commit " + commit.id()
                + (commit.isMerge() ? ", reversing\nchanges made to " + parent : "") + ".\n";
    }
}
