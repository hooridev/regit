package dev.hoori.regit;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.GitFiles.Lock;

/** Manages remote-tracking refs ({@code refs/remotes/*}), {@code fetch}, {@code push} options and branch tracking. */
final class Remotes {
    private Remotes() {}

    static List<Remote> list(Layout layout) throws IOException {
        var result = new ArrayList<Remote>();
        for (var e : GitConfig.remotes(layout).entrySet()) {
            result.add(new Remote(layout, e.getKey(), e.getValue()));
        }
        return Collections.unmodifiableList(result);
    }

    static Remote require(Layout layout, String name) throws IOException {
        String url = GitConfig.remoteUrl(layout, Objects.requireNonNull(name, "name"))
                .orElseThrow(() -> new IOException("No such remote: " + name));
        return new Remote(layout, name, url);
    }

    static List<RemoteBranch> remoteBranches(Layout layout) throws IOException {
        var names = new TreeSet<String>();
        Path base = layout.common().resolve("refs/remotes");
        if (Files.isDirectory(base)) {
            try (var stream = Files.walk(base)) {
                for (Path p : stream.filter(Files::isRegularFile).toList()) {
                    String rel = base.relativize(p).toString().replace(p.getFileSystem().getSeparator(), "/");
                    if (!rel.endsWith(".lock") && !rel.endsWith("/HEAD")) names.add(rel);
                }
            }
        }
        Path packed = layout.common().resolve("packed-refs");
        if (Files.isRegularFile(packed)) {
            try (var lines = Files.lines(packed)) {
                for (String line : lines.toList()) {
                    if (line.length() > 54 && line.startsWith(" refs/remotes/", 40)) {
                        String rel = line.substring(54);
                        if (!rel.endsWith("/HEAD")) names.add(rel);
                    }
                }
            }
        }
        var result = new ArrayList<RemoteBranch>(names.size());
        for (String full : names) {
            int slash = full.indexOf('/');
            if (slash > 0 && slash + 1 < full.length()) {
                result.add(new RemoteBranch(layout, full.substring(0, slash), full.substring(slash + 1)));
            }
        }
        return Collections.unmodifiableList(result);
    }

    static Map<String, String> trackingTips(Layout layout, String remoteName) throws IOException {
        var tips = new TreeMap<String, String>();
        String prefix = "refs/remotes/" + remoteName + "/";
        Path packed = layout.common().resolve("packed-refs");
        if (Files.isRegularFile(packed)) {
            try (var lines = Files.lines(packed)) {
                for (String line : lines.toList()) {
                    if (line.length() > 41 + prefix.length() && line.startsWith(" " + prefix, 40)) {
                        String branch = line.substring(41 + prefix.length());
                        if (!branch.equals("HEAD")) tips.put(branch, GitFiles.id(line.substring(0, 40)));
                    }
                }
            }
        }
        Path dir = layout.common().resolve(prefix);
        if (Files.isDirectory(dir)) {
            try (var stream = Files.walk(dir)) {
                for (Path p : stream.filter(Files::isRegularFile).toList()) {
                    String rel = dir.relativize(p).toString().replace(p.getFileSystem().getSeparator(), "/");
                    if (rel.endsWith(".lock") || rel.equals("HEAD")) continue;
                    String content = GitFiles.line(p);
                    if (!content.startsWith("ref: ")) tips.put(rel, GitFiles.id(content));
                }
            }
        }
        return tips;
    }

    record Refs(Map<String, String> heads, String defaultBranch, Map<String, String> tags) {}

    /** Pull needs the exact advertised tips, including branches whose tracking ref did not change. */
    record Fetch(FetchResult result, Map<String, String> heads, String defaultBranch) {}

    static Fetch fetch(Layout layout, ObjectsDb db, Remote remote, FetchOptions options, boolean clone,
                       Identity actor) throws IOException {
        String remoteName = remote.nameIn(layout);
        Objects.requireNonNull(options, "options");
        Map<String, String> existing = trackingTips(layout, remoteName);
        Refs refs;
        if (remote.isHttp() || remote.isSsh()) {
            try (var connection = options.transport().open(remote)) {
                refs = connection.fetchAll(existing, db, clone);
            }
        } else {
            Layout source = Layout.open(resolveRemotePath(layout, remote.url()));
            var sourceDb = new ObjectsDb(source.common());
            var heads = new TreeMap<String, String>();
            for (String branch : Branches.names(source)) {
                String tip = source.tip(branch);
                if (tip == null) continue;
                heads.put(branch, tip);
                if (!clone) LocalTransfer.copy(tip, existing.get(branch), sourceDb, db);
            }
            var tags = new TreeMap<String, String>();
            if (clone) {
                var revisions = new Revisions(source, sourceDb);
                for (String tag : Tags.names(source)) tags.put(tag, revisions.readRef("refs/tags/" + tag, 0));
                for (String id : Reachable.cloneObjects(heads.values(), tags.values(), sourceDb)) sourceDb.copyTo(id, db);
            }
            refs = new Refs(heads, clone ? source.currentBranchOptional().orElse(null) : null, tags);
        }
        for (var tag : refs.tags().entrySet()) Tags.create(layout, tag.getKey(), tag.getValue());
        var remoteHeads = refs.heads();
        var updated = new LinkedHashMap<RemoteBranch, String>();
        var logs = new Reflogs(layout, actor);
        var revisions = new Revisions(layout, db);
        for (var e : remoteHeads.entrySet()) {
            String branch = e.getKey();
            String tip = e.getValue();
            writeRemoteRef(layout, revisions, logs, remoteName, branch, tip, clone ? "clone" : "fetch " + remoteName);
            if (!tip.equals(existing.get(branch))) {
                updated.put(new RemoteBranch(layout, remoteName, branch), tip);
            }
        }

        var pruned = new LinkedHashSet<RemoteBranch>();
        if (options.isPrune()) {
            for (String localBranch : existing.keySet()) {
                if (!remoteHeads.containsKey(localBranch)) {
                    deleteRemoteRef(layout, remoteName, localBranch);
                    pruned.add(new RemoteBranch(layout, remoteName, localBranch));
                }
            }
        }
        return new Fetch(new FetchResult(remote, updated, pruned), remoteHeads, refs.defaultBranch());
    }

    static String push(Layout layout, ObjectsDb db, Remote remote, String localBranch, String destination,
                       PushOptions options, Identity actor) throws IOException {
        String remoteName = remote.nameIn(layout);
        Objects.requireNonNull(options, "options");
        GitFiles.branch(destination);

        String expectedLease = null;
        boolean useLease = options.isForceWithLease();
        if (useLease) {
            if (options.expectedLease() != null) {
                expectedLease = new Revisions(layout, db).resolveCommit(options.expectedLease());
            } else {
                expectedLease = trackingTips(layout, remoteName).get(destination);
            }
        }

        String resultTip;
        if (options.isDelete()) {
            if (remote.isHttp() || remote.isSsh()) {
                try (var connection = options.transport().open(remote)) {
                    connection.deleteBranch(destination, useLease, expectedLease);
                }
            } else {
                deleteRemoteBranchLocal(resolveRemotePath(layout, remote.url()), destination, useLease, expectedLease);
            }
            deleteRemoteRef(layout, remoteName, destination);
            resultTip = null;
        } else {
            String tip = layout.require(localBranch);
            if (remote.isHttp() || remote.isSsh()) {
                try (var connection = options.transport().open(remote)) {
                    resultTip = connection.push(destination, tip, db, options.isForce(), useLease, expectedLease);
                }
            } else {
                resultTip = pushLocal(resolveRemotePath(layout, remote.url()), db, destination, tip,
                        options.isForce(), useLease, expectedLease);
            }
            writeRemoteRef(layout, new Revisions(layout, db), new Reflogs(layout, actor),
                    remoteName, destination, tip, "update by push");
            if (options.isSetUpstream()) {
                GitConfig.setUpstream(layout, localBranch, remoteName, destination);
            }
        }
        return resultTip;
    }

    static String pushLocal(Path remotePath, ObjectsDb localDb, String destination, String tip,
                            boolean force, boolean useLease, String expectedLease) throws IOException {
        Layout otherLayout = Layout.open(remotePath);
        ObjectsDb otherDb = new ObjectsDb(otherLayout.common());
        try (var guard = new Lock(otherLayout.common().resolve("regit-operation"));
             var ref = new Lock(otherLayout.ref(destination))) {
            otherLayout.available(destination);
            String old = otherLayout.tip(destination);
            if (useLease) {
                if (!Objects.equals(old, expectedLease)) {
                    throw new RemoteException(RemoteException.Reason.STALE_LEASE, "Stale remote ref (force-with-lease): expected "
                            + Objects.toString(expectedLease, "<absent>") + ", found " + Objects.toString(old, "<absent>"));
                }
            } else if (!force && old != null && !new History(localDb).contains(tip, old)) {
                throw new RemoteException(RemoteException.Reason.NON_FAST_FORWARD, "Non-fast-forward push");
            }
            if (old == null) Branches.prepareNew(otherLayout, destination);
            LocalTransfer.copy(tip, old, localDb, otherDb);
            new Reflogs(otherLayout, null).receive(ref, old, tip);
            return tip;
        }
    }

    static void deleteRemoteBranchLocal(Path remotePath, String destination,
                                        boolean useLease, String expectedLease) throws IOException {
        Layout otherLayout = Layout.open(remotePath);
        try (var guard = new Lock(otherLayout.common().resolve("regit-operation"));
             var ref = new Lock(otherLayout.ref(destination))) {
            otherLayout.available(destination);
            String old = otherLayout.tip(destination);
            if (old == null) throw new IOException("Missing remote branch: " + destination);
            if (useLease && !old.equals(expectedLease)) {
                throw new RemoteException(RemoteException.Reason.STALE_LEASE, "Stale remote ref (force-with-lease): expected "
                        + Objects.toString(expectedLease, "<absent>") + ", found " + old);
            }
            deleteRefFileAndPacked(otherLayout, "refs/heads/" + destination, otherLayout.ref(destination));
        }
    }

    static Optional<BranchTracking> tracking(Layout layout, ObjectsDb db, String localBranch) throws IOException {
        var optUpstream = GitConfig.upstream(layout, localBranch);
        if (optUpstream.isEmpty()) return Optional.empty();
        var u = optUpstream.get();
        RemoteBranch rb = new RemoteBranch(layout, u.remote(), u.branch());
        String localTip = layout.tip(localBranch);
        String remoteTip = trackingTips(layout, u.remote()).get(u.branch());
        if (remoteTip == null) return Optional.of(new BranchTracking(rb, 0, 0, true));
        if (localTip == null || localTip.equals(remoteTip)) return Optional.of(new BranchTracking(rb, 0, 0));
        var history = new History(db);
        int ahead = history.walk(Log.range(remoteTip, localTip), layout).size();
        int behind = history.walk(Log.range(localTip, remoteTip), layout).size();
        return Optional.of(new BranchTracking(rb, ahead, behind));
    }

    private static void writeRemoteRef(Layout layout, Revisions revisions, Reflogs logs, String remoteName,
                                       String branch, String tip, String message) throws IOException {
        String name = "refs/remotes/" + remoteName + "/" + GitFiles.branch(branch);
        try (var lock = new Lock(layout.common().resolve(name))) {
            logs.ref(lock, revisions.readRef(name, 0), tip, message);
        }
    }

    static void deleteRemoteRef(Layout layout, String remoteName, String branch) throws IOException {
        String fullRef = "refs/remotes/" + remoteName + "/" + GitFiles.branch(branch);
        Path loose = layout.common().resolve(fullRef);
        try (var ref = new Lock(loose)) {
            deleteRefFileAndPacked(layout, fullRef, loose);
        }
    }

    static void deleteRefFileAndPacked(Layout layout, String fullRef, Path loose) throws IOException {
        Path packed = layout.common().resolve("packed-refs");
        try (var lock = new Lock(packed)) {
            if (Files.exists(packed)) {
                var kept = new ArrayList<String>();
                boolean removed = false;
                boolean dropPeel = false;
                for (String line : Files.readAllLines(packed)) {
                    if (dropPeel && line.startsWith("^")) continue;
                    dropPeel = false;
                    if (line.length() > 41 && !line.startsWith("#") && !line.startsWith("^")
                            && line.charAt(40) == ' ' && line.substring(41).equals(fullRef)) {
                        removed = true;
                        dropPeel = true;
                        continue;
                    }
                    kept.add(line);
                }
                if (removed) {
                    lock.publish(String.join("\n", kept) + (kept.isEmpty() ? "" : "\n"));
                }
            }
            Files.deleteIfExists(loose);
            if (fullRef.startsWith("refs/heads/") || fullRef.startsWith("refs/remotes/"))
                Files.deleteIfExists(Reflogs.path(layout, loose));
        }
    }

    private static Path resolveRemotePath(Layout layout, String url) {
        if (url.startsWith("file:")) return Path.of(URI.create(url));
        Path p = Path.of(url);
        if (p.isAbsolute()) return p;
        Path base = layout.root() != null ? layout.root() : layout.common();
        return base.resolve(p).normalize();
    }
}
