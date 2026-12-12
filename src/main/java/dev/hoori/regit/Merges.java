package dev.hoori.regit;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.GitFiles.Lock;

/** Handles {@code git merge} modes ({@code --no-ff}, {@code --ff-only}, {@code --no-commit}, conflicts, {@code --abort}) and {@code --ours}/{@code --theirs}. */
final class Merges {
    private Merges() {}

    static MergeResult merge(Layout layout, ObjectsDb db, Trees trees, ContentMerge contentMerge,
                             String sourceId, String sourceLabel, Identity who, String message,
                             MergeOptions options) throws IOException {
        if (layout.root() == null) throw new IOException("Operation requires a worktree");
        Objects.requireNonNull(who, "committer");
        Objects.requireNonNull(options, "options");
        var work = new WorkingTree(layout.root(), db);
        Optional<String> attached = layout.currentBranchOptional();
        try (var head = new Lock(layout.head());
             var ref = attached.isPresent() ? new Lock(layout.ref(attached.get())) : null) {
            String old = attached.isPresent()
                    ? layout.tip(attached.get())
                    : new Revisions(layout, db).resolveHeadOptional();
            var history = new History(db);

            // Unborn branch
            if (old == null) {
                if (options.mode() == MergeOptions.Mode.NO_FF) {
                    throw new IOException("Cannot create non-fast-forward merge on unborn branch");
                }
                checkoutAndPublish(layout, db, trees, work, null, sourceId, () ->
                        Reflogs.advance(layout, head, ref, old, sourceId, who, "merge " + sourceLabel + ": Fast-forward"));
                return MergeResult.of(MergeResult.Status.FAST_FORWARD,
                        Optional.of(Revision.parse(db.read(sourceId, "commit")).toCommit(sourceId)), Set.of());
            }

            // Already up to date
            if (old.equals(sourceId) || history.contains(old, sourceId)) {
                return MergeResult.of(MergeResult.Status.ALREADY_UP_TO_DATE,
                        Optional.of(Revision.parse(db.read(old, "commit")).toCommit(old)), Set.of());
            }

            // Fast-forward possible?
            boolean canFastForward = history.contains(sourceId, old);
            if (canFastForward && options.mode() != MergeOptions.Mode.NO_FF) {
                checkoutAndPublish(layout, db, trees, work, old, sourceId, () ->
                        Reflogs.advance(layout, head, ref, old, sourceId, who, "merge " + sourceLabel + ": Fast-forward"));
                return MergeResult.of(MergeResult.Status.FAST_FORWARD,
                        Optional.of(Revision.parse(db.read(sourceId, "commit")).toCommit(sourceId)), Set.of());
            }
            if (!canFastForward && options.mode() == MergeOptions.Mode.FF_ONLY) {
                throw new IOException("Not possible to fast-forward, aborting");
            }

            Map<String, Entry> oursMap = snapshot(db, trees, old);
            Map<String, Entry> theirsMap = snapshot(db, trees, sourceId);
            Map<String, Entry> baseMap = canFastForward
                    ? oursMap
                    : snapshot(db, trees, history.base(old, sourceId));

            var outcome = new ThreeWay(db, contentMerge).mergeWithConflicts(
                    baseMap, oursMap, theirsMap, "HEAD", sourceLabel, options.isAllowConflicts());

            String mergeMsg = message != null ? message : ("Merge " + sourceLabel + "\n");
            if (outcome.hasConflicts() || options.isNoCommit()) {
                work.checkoutIndex(layout, oursMap, outcome, false, () -> {
                    Files.writeString(layout.admin().resolve("ORIG_HEAD"), old + "\n");
                    Files.writeString(layout.admin().resolve("MERGE_MSG"), mergeMsg);
                    Files.writeString(layout.admin().resolve("MERGE_HEAD"), sourceId + "\n");
                });
                return MergeResult.of(outcome.hasConflicts() ? MergeResult.Status.CONFLICTED : MergeResult.Status.STAGED_NO_COMMIT,
                        Optional.empty(), outcome.conflicts().keySet());
            }

            String tip = new Revision(trees.write(outcome.resolved()), List.of(old, sourceId),
                    who.header(), mergeMsg).write(db, who);
            work.checkoutIndex(layout, oursMap, outcome, false, () ->
                    Reflogs.advance(layout, head, ref, old, tip, who, "merge " + sourceLabel + ": " + mergeMsg));
            return MergeResult.of(MergeResult.Status.MERGED,
                    Optional.of(Revision.parse(db.read(tip, "commit")).toCommit(tip)), Set.of());
        }
    }

    static void abortMerge(Layout layout, ObjectsDb db, Trees trees) throws IOException {
        if (layout.root() == null) throw new IOException("Operation requires a worktree");
        Path mergeHead = layout.admin().resolve("MERGE_HEAD");
        if (!Files.exists(mergeHead)) throw new IOException("There is no merge to abort");
        var work = new WorkingTree(layout.root(), db);
        String headId = new Revisions(layout, db).resolveHeadOptional();
        work.abort(layout, snapshot(db, trees, headId), () -> {
            Files.deleteIfExists(mergeHead);
            Files.deleteIfExists(layout.admin().resolve("MERGE_MSG"));
            Files.deleteIfExists(layout.admin().resolve("MERGE_MODE"));
            Files.deleteIfExists(layout.admin().resolve("ORIG_HEAD"));
        });
    }

    /** Materialize stage 2 ({@code --ours}) or stage 3 ({@code --theirs}) into the working tree. */
    static void checkoutConflictSide(Layout layout, ObjectsDb db, int stage, List<String> paths) throws IOException {
        if (layout.root() == null) throw new IOException("Operation requires a worktree");
        var work = new WorkingTree(layout.root(), db);
        String label = stage == 2 ? "ours" : "theirs";
        var entries = new LinkedHashMap<String, Entry>();
        for (String path : paths) {
            Map<Integer, Entry> stages = Index.conflictStages(layout.index(), path);
            Entry side = stages.get(stage);
            if (side == null) throw new IOException("Path does not have " + label + " conflict stage: " + path);
            entries.put(path, side);
        }
        for (var e : entries.entrySet()) {
            work.materializeEntry(e.getKey(), e.getValue(), false);
        }
    }

    private static void checkoutAndPublish(Layout layout, ObjectsDb db, Trees trees, WorkingTree work,
                                           String oldTip, String newTip, WorkingTree.Publish publish) throws IOException {
        work.checkoutIndex(layout, snapshot(db, trees, oldTip),
                new ThreeWay.Outcome(snapshot(db, trees, newTip), Map.of()), false, publish);
    }

    private static Map<String, Entry> snapshot(ObjectsDb db, Trees trees, String tip) throws IOException {
        return tip == null ? Map.of() : trees.flatten(Revision.parse(db.read(tip, "commit")).tree());
    }
}
