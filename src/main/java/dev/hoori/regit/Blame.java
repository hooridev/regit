package dev.hoori.regit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Pass unchanged lines back to their parents. Only lines still attributed to a revision need tracing. */
final class Blame {
    private record Source(String id, String path, String blob) {}
    private record Line(int result, int position) {}
    private record Pending(Source source, List<Line> lines) {}

    private final ObjectsDb db;
    private final History history;
    private final Revisions revisions;

    Blame(Layout layout, ObjectsDb db) {
        this.db = db;
        history = new History(db);
        revisions = new Revisions(layout, db);
    }

    List<BlameLine> lines(CommitRef from, String path) throws IOException {
        String id = revisions.resolveCommit(from);
        Entry file = revisions.findTreeEntry(history.read(id).tree(), path);
        if (!regular(file)) throw new IOException("Expected a regular file in " + id + ": " + path);
        var text = read(file.hash());
        var result = new BlameLine[text.size()];
        var all = new ArrayList<Line>(text.size());
        for (int i = 0; i < text.size(); i++) all.add(new Line(i, i));
        var pending = new ArrayDeque<Pending>();
        if (!all.isEmpty()) pending.add(new Pending(new Source(id, path, file.hash()), all));

        while (!pending.isEmpty()) {
            Pending task = pending.pop();
            Source source = task.source();
            Revision revision = history.read(source.id());
            var remaining = task.lines();
            var parents = parents(source, revision);
            // A merge that took the entire file from one parent needs no line comparison.
            if (!parents.isEmpty() && source.blob().equals(parents.getFirst().blob())) {
                pending.push(new Pending(parents.getFirst(), remaining));
                continue;
            }
            if (!parents.isEmpty()) {
                var current = source.blob().equals(file.hash()) ? text : read(source.blob());
                for (Source parent : parents) {
                    var edits = align(read(parent.blob()), current);
                    var inherited = new ArrayList<Line>();
                    remaining = split(remaining, edits, inherited);
                    if (!inherited.isEmpty()) pending.push(new Pending(parent, inherited));
                    if (remaining.isEmpty()) break;
                }
            }
            if (!remaining.isEmpty()) {
                Commit commit = revision.toCommit(source.id());
                for (Line line : remaining) {
                    result[line.result()] = new BlameLine(line.result() + 1, text.get(line.result()), commit,
                            source.path(), line.position() + 1);
                }
            }
        }
        return List.of(result);
    }

    /**
     * Match common suffixes first when several blocks end with the same lines. For a pure
     * insertion or deletion, keep repeated separators with the preceding unchanged block.
     * Only move a boundary while the two lines it would match are identical.
     */
    private static List<MyersDiff.Edit> align(List<String> parent, List<String> child) {
        var backwards = MyersDiff.diff(parent.reversed(), child.reversed());
        var result = new ArrayList<MyersDiff.Edit>(backwards.size());
        int i = backwards.size();
        while (i > 0) {
            var edit = backwards.get(--i);
            int a = parent.size() - edit.endA(), endA = parent.size() - edit.startA();
            int b = child.size() - edit.endB(), endB = child.size() - edit.startB();
            int shift = 0;
            if (a == endA || b == endB) {
                int limit = i == 0 ? child.size() : child.size() - backwards.get(i - 1).endB();
                while (endB + shift < limit && parent.get(a + shift).equals(child.get(b + shift))) shift++;
            }
            a += shift;
            b += shift;
            if (!result.isEmpty() && result.getLast().endB() == b) {
                var previous = result.removeLast();
                a = previous.startA();
                b = previous.startB();
            }
            result.add(new MyersDiff.Edit(a, endA + shift, b, endB + shift));
            joinUnchangedBlock(parent, child, result);
        }
        return result;
    }

    /** A replacement and two insertions can split attribution across an intact block and
     * an edited copy. Prefer the intact block at its original offset when it matches in full. */
    private static void joinUnchangedBlock(List<String> parent, List<String> child, List<MyersDiff.Edit> edits) {
        int i = edits.size() - 3;
        if (i < 0) return;
        var first = edits.get(i);
        var middle = edits.get(i + 1);
        var last = edits.get(i + 2);
        if (first.startA() == first.endA() || middle.startA() != middle.endA() || last.startA() != last.endA()) return;
        int start = first.startB() + first.endA() - first.startA();
        int end = start + last.startA() - first.endA();
        if (start >= first.endB() || end > last.startB()) return;
        if (!parent.subList(first.endA(), last.startA()).equals(child.subList(start, end))) return;
        edits.set(i, new MyersDiff.Edit(first.startA(), first.endA(), first.startB(), start));
        edits.set(i + 1, new MyersDiff.Edit(last.startA(), last.endA(), end, last.endB()));
        edits.removeLast();
    }

    /** Each edit maps a half-open range in the parent (A) to a range in the child (B). */
    private static List<Line> split(List<Line> lines, List<MyersDiff.Edit> edits, List<Line> inherited) {
        var changed = new ArrayList<Line>();
        int i = 0, offset = 0;
        for (Line line : lines) {
            while (i < edits.size() && edits.get(i).endB() <= line.position()) {
                var edit = edits.get(i++);
                offset = edit.endA() - edit.endB();
            }
            if (i < edits.size() && edits.get(i).startB() <= line.position()) changed.add(line);
            else inherited.add(new Line(line.result(), line.position() + offset));
        }
        return changed;
    }

    private List<Source> parents(Source source, Revision revision) throws IOException {
        var parents = new ArrayList<Source>();
        for (String id : revision.parents()) {
            String tree = history.read(id).tree();
            if (tree.equals(revision.tree())) return List.of(new Source(id, source.path(), source.blob()));
            Entry entry = revisions.findTreeEntry(tree, source.path());
            Source parent;
            if (regular(entry)) parent = new Source(id, source.path(), entry.hash());
            else if (entry == null) parent = renamedFrom(id, tree, revision.tree(), source);
            else continue;
            if (parent == null) continue;
            if (parent.blob().equals(source.blob())) return List.of(parent);
            parents.add(parent);
        }
        return parents;
    }

    /** Follow a rename only when the deleted and added files are each other's unique best match. */
    private Source renamedFrom(String id, String parent, String current, Source source) throws IOException {
        var old = bestMatch(source.blob(), filesOnlyIn(id, parent, current));
        if (old == null) return null;
        var destination = bestMatch(old.blob(), filesOnlyIn(source.id(), current, parent));
        return source.equals(destination) ? old : null;
    }

    private Source bestMatch(String blob, List<Source> candidates) throws IOException {
        Source best = null;
        for (Source candidate : candidates) {
            if (!blob.equals(candidate.blob())) continue;
            if (best != null) return null;
            best = candidate;
        }
        if (best != null || candidates.isEmpty()) return best;

        byte[] content = db.read(blob, "blob");
        int highest = DiffOptions.defaults().renameThreshold() - 1;
        for (Source candidate : candidates) {
            byte[] data = db.read(candidate.blob(), "blob");
            if (DiffEngine.isBinary(data)) continue;
            int score = DiffEngine.similarityPercent(content, data);
            if (score > highest) {
                best = candidate;
                highest = score;
            } else if (score == highest) best = null;
        }
        return best;
    }

    /** Skip unchanged directories, including when a file first appears in a large tree. */
    private List<Source> filesOnlyIn(String id, String tree, String other) throws IOException {
        record Pair(String tree, String other, String prefix) {}
        var pending = new ArrayDeque<Pair>();
        pending.push(new Pair(tree, other, ""));
        var files = new ArrayList<Source>();
        while (!pending.isEmpty()) {
            var pair = pending.pop();
            var opposite = pair.other() == null ? Map.<String, Entry>of() : history.treeEntries(pair.other());
            for (var item : history.treeEntries(pair.tree()).entrySet()) {
                var entry = item.getValue();
                var previous = opposite.get(item.getKey());
                if (entry.equals(previous)) continue;
                if (entry.mode() == Entry.TREE) {
                    String subtree = previous != null && previous.mode() == Entry.TREE ? previous.hash() : null;
                    pending.push(new Pair(entry.hash(), subtree, pair.prefix() + item.getKey() + "/"));
                } else if (previous == null && regular(entry)) {
                    files.add(new Source(id, pair.prefix() + item.getKey(), entry.hash()));
                }
            }
        }
        return files;
    }

    private static boolean regular(Entry entry) {
        return entry != null && (entry.mode() == Entry.FILE || entry.mode() == Entry.EXEC);
    }

    private List<String> read(String blob) throws IOException {
        byte[] bytes = db.read(blob, "blob");
        if (DiffEngine.isBinary(bytes)) throw new IOException("Cannot blame a binary file");
        return MyersDiff.splitLines(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }
}
