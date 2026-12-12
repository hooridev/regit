package dev.hoori.regit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Apply selected text changes to the index. The working file is never written. */
final class HunkStaging {
    private HunkStaging() {}

    static void apply(Layout layout, ObjectsDb db, WorkingTree work, FileDiff file,
                      List<DiffHunk> selection, boolean reverse) throws IOException {
        String path = file.path();
        GitFiles.path(path);
        if (file.binary() || file.change() == FileDiff.Change.RENAMED || file.change() == FileDiff.Change.TYPE_CHANGED)
            throw new IOException("Expected a text change at " + path);
        var selected = new HashSet<>(selection);
        if (selected.isEmpty() || selected.size() != selection.size() || !new HashSet<>(file.hunks()).containsAll(selected))
            throw new IllegalArgumentException("Select distinct hunks from the supplied file diff");

        try (var lock = new GitFiles.Lock(layout.index())) {
            var records = Index.readAll(layout.index());
            var result = new ArrayList<Index.EntryRecord>(records.size());
            Index.EntryRecord current = null;
            for (var record : records) {
                if (!record.path().equals(path)) {
                    result.add(record);
                    continue;
                }
                if (record.stage() != 0 || current != null) throw new IOException("Unmerged index path: " + path);
                current = record;
            }
            if (!reverse && current == null) throw new IOException("Path is not in the index: " + path);
            if (reverse && current != null && current.intentToAdd()) throw new IOException("Intent-to-add path: " + path);
            Entry index = current == null || current.intentToAdd() ? null : current.entry();
            Entry other;
            if (reverse) {
                var revisions = new Revisions(layout, db);
                String head = revisions.resolveHeadOptional();
                other = head == null ? null : revisions.findTreeEntry(Revision.parse(db.read(head, "commit")).tree(), path);
            } else {
                Staging.stagingPath(work, path);
                other = work.inspect(path, false);
            }
            Entry old = reverse ? other : index;
            Entry next = reverse ? index : other;
            if (!matches(old, path, file.oldPath(), file.oldId(), file.oldMode())
                    || !matches(next, path, file.newPath(), file.newId(), file.newMode()))
                throw new IOException("Stale file diff: " + path);
            if ((old == null || next == null) && (file.hunks().size() != 1 || old == next))
                throw new IOException("Invalid whole-file change: " + path);
            if (current == null) {
                // Undoing a staged deletion must not displace a separately staged file or directory.
                for (var record : result) {
                    if (record.path().startsWith(path + "/") || path.startsWith(record.path() + "/"))
                        throw new IOException("Index path conflict: " + path);
                }
            }

            byte[] original = index == null ? new byte[0] : db.read(index.hash(), "blob");
            byte[] content = applyText(original, file, selected, reverse, other);
            if (other != null) {
                // A content selection must not silently stage or undo a separate chmod.
                int mode = index == null ? other.mode() : index.mode();
                var entry = new Entry(mode, db.put("blob", content));
                result.add(new Index.EntryRecord(path, entry, 0, false));
            }
            lock.publish(Index.encodeRecords(layout, db, result));
        }
    }

    private static boolean matches(Entry entry, String path, String name, String id, Integer mode) {
        if (entry == null) return name == null && id == null && mode == null;
        return (entry.mode() == Entry.FILE || entry.mode() == Entry.EXEC)
                && path.equals(name) && entry.hash().equals(id) && Objects.equals(entry.mode(), mode);
    }

    /** Rebuild both the full target and the selection from the same immutable index snapshot.
     * Checking the full target's ID also catches edits outside the selected hunks and lossy decoding. */
    private static byte[] applyText(byte[] original, FileDiff file, Set<DiffHunk> selected, boolean reverse, Entry other)
            throws IOException {
        if (DiffEngine.isBinary(original)) throw new IOException("Binary index content: " + file.path());
        var lines = MyersDiff.splitLines(UTF_8.newDecoder().decode(ByteBuffer.wrap(original)).toString());
        var full = new StringBuilder();
        var partial = new StringBuilder();
        int pos = 0;
        var added = reverse ? DiffLine.Kind.DELETED : DiffLine.Kind.ADDED;
        var removed = reverse ? DiffLine.Kind.ADDED : DiffLine.Kind.DELETED;
        for (var hunk : file.hunks()) {
            int count = reverse ? hunk.newCount() : hunk.oldCount();
            int start = (reverse ? hunk.newStart() : hunk.oldStart()) - (count == 0 ? 0 : 1);
            if (start < pos || start > lines.size()) throw new IOException("Invalid hunk position");
            while (pos < start) {
                full.append(lines.get(pos));
                partial.append(lines.get(pos++));
            }
            boolean take = selected.remove(hunk);
            for (var line : hunk.lines()) {
                if (line.kind() != added) {
                    if (pos >= lines.size() || !lines.get(pos).equals(line.content()))
                        throw new IOException("Hunk does not match the index: " + file.path());
                    pos++;
                }
                if (line.kind() != removed) full.append(line.content());
                if (line.kind() != (take ? removed : added)) partial.append(line.content());
            }
            if (pos - start != count) throw new IOException("Invalid hunk length");
        }
        while (pos < lines.size()) {
            full.append(lines.get(pos));
            partial.append(lines.get(pos++));
        }
        byte[] target = full.toString().getBytes(UTF_8);
        String expected = other == null ? Index.EMPTY_BLOB_ID : other.hash();
        if (!selected.isEmpty() || DiffEngine.isBinary(target) || !ObjectsDb.blobId(target).equals(expected))
            throw new IOException("Diff does not reproduce the target as UTF-8 text: " + file.path());
        return partial.toString().getBytes(UTF_8);
    }
}
