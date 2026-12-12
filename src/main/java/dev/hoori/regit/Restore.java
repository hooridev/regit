package dev.hoori.regit;

import java.io.IOException;
import java.util.*;
import static dev.hoori.regit.GitFiles.Lock;

/** Literal path selection, including tracked descendants of a directory. */
final class Restore {
    private Restore() {}

    private static Set<String> select(List<String> paths, List<Index.EntryRecord> index,
                                      Map<String, Entry> source) throws IOException {
        var candidates = new TreeSet<>(source.keySet());
        for (var record : index) candidates.add(record.path());
        if (paths.isEmpty()) return candidates;
        var selected = new HashSet<String>();
        for (String path : paths) {
            boolean found = candidates.contains(path);
            if (found) selected.add(path);
            String prefix = path + "/";
            for (String child : candidates.tailSet(prefix)) {
                if (!child.startsWith(prefix)) break;
                found = true;
                selected.add(child);
            }
            if (!found) throw new IOException("Unknown path: " + path);
        }
        return selected;
    }

    /** Replace the selected index entries (including all conflict stages) without writing working files. */
    static void unstage(Layout layout, ObjectsDb db, Map<String, Entry> head, List<String> paths) throws IOException {
        try (var lock = new Lock(layout.index())) {
            var records = Index.readAll(layout.index());
            var selected = select(paths, records, head);
            var kept = new TreeSet<String>();
            var result = new ArrayList<Index.EntryRecord>();
            for (var record : records) {
                if (!selected.contains(record.path())) {
                    kept.add(record.path());
                    result.add(record);
                }
            }
            for (String path : selected) {
                Entry entry = head.get(path);
                if (entry == null) continue;
                // Never silently unstage an unselected file to make room for a directory or vice versa.
                for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
                    if (kept.contains(path.substring(0, i))) throw new IOException("Index path conflict: " + path);
                }
                String child = kept.ceiling(path + "/");
                if (child != null && child.startsWith(path + "/")) throw new IOException("Index path conflict: " + path);
                result.add(new Index.EntryRecord(path, entry, 0, false));
            }
            lock.publish(Index.encodeWithTrees(layout, db, result, false).bytes());
        }
    }

    /** A null source means the index itself. Hold the lock for a stable view, but never publish it. */
    static void restore(Layout layout, WorkingTree work, Map<String, Entry> source, List<String> paths) throws IOException {
        if (paths.isEmpty()) throw new IOException("Specify at least one path to restore");
        try (var lock = new Lock(layout.index())) {
            var records = Index.readAll(layout.index());
            var selected = select(paths, records, source == null ? Map.of() : source);
            var tracked = new HashSet<String>();
            var target = new HashMap<String, Entry>();
            for (var record : records) {
                if (!selected.contains(record.path())) continue;
                tracked.add(record.path());
                if (source == null) {
                    if (record.stage() != 0) throw new IOException("Unmerged path: " + record.path());
                    target.put(record.path(), record.entry());
                }
            }
            if (source != null) {
                for (String path : selected) if (source.containsKey(path)) target.put(path, source.get(path));
            }
            work.restore(tracked, target);
        }
    }
}
