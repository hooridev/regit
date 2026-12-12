package dev.hoori.regit;

import java.io.IOException;
import java.util.*;

/** Select a complete transfer relative to one commit known to the receiver.
 * Equal subtree IDs prune whole directories without reading their contents.
 */
final class Reachable {
    static Set<String> difference(String tip, String have, ObjectsDb db) throws IOException {
        return select(tip, have, db, false);
    }

    /** Check the type and presence of every newly referenced object before promoting a received pack. */
    static Set<String> verifiedDifference(String tip, String have, ObjectsDb db) throws IOException {
        return select(tip, have, db, true);
    }

    /** Clone complete branch and tag graphs once, even when many refs share history. */
    static Set<String> cloneObjects(Collection<String> heads, Collection<String> tags, ObjectsDb db) throws IOException {
        var objects = new LinkedHashMap<String, String>();
        var commits = new ArrayDeque<>(heads);
        for (String tag : tags) {
            String id = tag;
            while (!objects.containsKey(id)) {
                var value = db.get(id);
                switch (value.type()) {
                    case "tag" -> {
                        objects.put(id, "tag");
                        id = Revisions.tagTarget(value.data());
                        continue;
                    }
                    case "commit" -> commits.add(id);
                    case "tree" -> tree(id, null, db, objects, false);
                    case "blob" -> objects.put(id, "blob");
                    default -> throw new IOException("Unknown tag target type");
                }
                break;
            }
        }
        return select(commits, null, db, false, objects);
    }

    private static Set<String> select(String tip, String have, ObjectsDb db, boolean verify) throws IOException {
        return select(new ArrayDeque<>(List.of(tip)), have, db, verify, new LinkedHashMap<>());
    }

    private static Set<String> select(ArrayDeque<String> commits, String have, ObjectsDb db, boolean verify,
                                      Map<String, String> needed) throws IOException {
        String baseline = have == null ? null : Revision.parse(db.read(have, "commit")).tree();
        while (!commits.isEmpty()) {
            String id = commits.pop();
            if (id.equals(have) || !add(needed, id, "commit")) continue;
            var commit = Revision.parse(db.read(id, "commit"));
            tree(commit.tree(), baseline, db, needed, verify);
            commits.addAll(commit.parents());
        }
        return needed.keySet();
    }

    private static boolean add(Map<String,String> needed, String id, String type) throws IOException {
        String previous = needed.putIfAbsent(id, type);
        if (previous != null && !previous.equals(type)) throw new IOException("Inconsistent type for " + id);
        return previous == null;
    }

    private record TreePair(String id, String base) {}

    private static void tree(String root, String baseline, ObjectsDb db, Map<String,String> needed, boolean verify)
            throws IOException {
        var pending = new ArrayDeque<TreePair>();
        pending.push(new TreePair(root, baseline));
        while (!pending.isEmpty()) {
            var pair = pending.pop();
            if (pair.id.equals(pair.base) || !add(needed, pair.id, "tree")) continue;
            var before = pair.base == null ? Map.<String,Entry>of() : Trees.entries(db.read(pair.base, "tree"));
            for (var item : Trees.entries(db.read(pair.id, "tree")).entrySet()) {
                Entry old = before.get(item.getKey()), next = item.getValue();
                if (next.equals(old) || next.mode() == Entry.GITLINK) continue;
                if (next.mode() == Entry.TREE)
                    pending.push(new TreePair(next.hash(), old != null && old.mode() == Entry.TREE ? old.hash() : null));
                else if (add(needed, next.hash(), "blob") && verify) db.read(next.hash(), "blob");
            }
        }
    }
}
