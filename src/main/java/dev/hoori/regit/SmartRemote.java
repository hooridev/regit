package dev.hoori.regit;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.PacketLines.*;
import static dev.hoori.regit.RemoteException.Reason.*;

/** Common SHA-1 smart protocol v0 for stateless HTTP and duplex SSH. */
abstract class SmartRemote implements Closeable {
    private static final String ZERO = "0".repeat(40);
    record Advertisement(Map<String, String> refs, Set<String> capabilities) {
        String defaultBranch(Map<String, String> heads) throws IOException {
            String prefix = "symref=HEAD:refs/heads/";
            for (String cap : capabilities) {
                if (cap.startsWith(prefix)) return GitFiles.branch(cap.substring(prefix.length()));
            }
            String head = refs.get("HEAD");
            for (var branch : heads.entrySet()) if (branch.getValue().equals(head)) return branch.getKey();
            return null;
        }
    }

    abstract Advertisement discover(String service) throws IOException;
    abstract InputStream rpc(String service, byte[] request, Path pack) throws IOException;

    static String responsePacket(InputStream in) throws IOException {
        String line;
        try { line = packet(in); }
        catch (IOException failure) { throw new RemoteException(PROTOCOL, "Invalid remote packet", failure); }
        if (line != null && line.startsWith("ERR ")) throw new RemoteException(REJECTED, line.substring(4));
        return line;
    }

    static Advertisement advertisement(InputStream in) throws IOException {
        Map<String, String> refs = new LinkedHashMap<>();
        Set<String> capabilities = new HashSet<>();
        for (String line; (line = responsePacket(in)) != null;) {
            int nul = line.indexOf('\0');
            if (nul >= 0) {
                capabilities.addAll(Arrays.asList(line.substring(nul + 1).split(" ")));
                line = line.substring(0, nul);
            }
            int space = line.indexOf(' ');
            if (space != 40 || line.length() == 41) throw new RemoteException(PROTOCOL, "Expected SHA-1 ref advertisement");
            try { refs.put(line.substring(41), GitFiles.id(line.substring(0, 40))); }
            catch (IOException invalid) { throw new RemoteException(PROTOCOL, "Invalid advertised object ID", invalid); }
        }
        return new Advertisement(refs, capabilities);
    }

    String fetch(String branch, String have, ObjectsDb db) throws IOException {
        var adv = discover("git-upload-pack");
        String tip = adv.refs.get("refs/heads/" + GitFiles.branch(branch));
        if (tip == null) throw new RemoteException(REJECTED, "Missing remote branch: " + branch);
        if (tip.equals(have)) return tip;
        download(adv, Set.of(tip), have == null ? Set.of() : Set.of(have), db);
        // A valid pack checksum alone does not prove that the advertised tip is connected.
        for (String object : Reachable.difference(tip, have, db)) {
            if (!db.contains(object)) throw new RemoteException(PROTOCOL, "Incomplete fetch, missing " + object);
        }
        return tip;
    }

    /** Fetch all remote branches ({@code refs/heads/*}) in one upload-pack round-trip. */
    Remotes.Refs fetchAll(Map<String, String> localTips, ObjectsDb db, boolean includeTags) throws IOException {
        var adv = discover("git-upload-pack");
        var remoteHeads = new TreeMap<String, String>();
        var tags = new TreeMap<String, String>();
        var wants = new LinkedHashSet<String>();
        for (var e : adv.refs.entrySet()) {
            if (e.getKey().startsWith("refs/heads/")) {
                String name = GitFiles.branch(e.getKey().substring(11));
                String oid = e.getValue();
                remoteHeads.put(name, oid);
                if (!db.contains(oid)) wants.add(oid);
            } else if (includeTags && e.getKey().startsWith("refs/tags/") && !e.getKey().endsWith("^{}")) {
                tags.put(GitFiles.tag(e.getKey().substring(10)), e.getValue());
                if (!db.contains(e.getValue())) wants.add(e.getValue());
            }
        }
        var refs = new Remotes.Refs(remoteHeads, includeTags ? adv.defaultBranch(remoteHeads) : null, tags);
        if (wants.isEmpty()) return refs;

        var haves = new LinkedHashSet<String>();
        for (String tip : localTips.values()) {
            if (tip != null && db.contains(tip)) haves.add(tip);
        }

        download(adv, wants, haves, db);
        var tips = new HashSet<>(remoteHeads.values());
        tips.retainAll(wants);
        for (String object : Reachable.cloneObjects(tips, tags.values(), db)) {
            if (!db.contains(object)) throw new RemoteException(PROTOCOL, "Incomplete fetch, missing " + object);
        }
        return refs;
    }

    private void download(Advertisement adv, Set<String> wants, Set<String> haves, ObjectsDb db) throws IOException {
        var request = new ByteArrayOutputStream();
        boolean first = true;
        for (String want : wants) {
            String cap = first && adv.capabilities.contains("ofs-delta") ? " ofs-delta" : "";
            packet(request, "want " + want + cap + "\n");
            first = false;
        }
        flushPacket(request);
        for (String have : haves) packet(request, "have " + have + "\n");
        packet(request, "done\n");

        try (var in = rpc("git-upload-pack", request.toByteArray(), null)) {
            String ack = responsePacket(in);
            if (ack == null || (!"NAK".equals(ack) && !(ack.startsWith("ACK ") && haves.contains(ack.substring(4))))) {
                throw new RemoteException(PROTOCOL, "Unexpected upload-pack response: " + ack);
            }
            try { Pack.unpack(in, db); }
            catch (FileSystemException local) { throw local; }
            catch (IOException malformed) { throw new RemoteException(PROTOCOL, "Invalid upload pack", malformed); }
        }
    }

    String push(String branch, String tip, ObjectsDb db) throws IOException {
        return push(branch, tip, db, false, false, null);
    }

    String push(String branch, String tip, ObjectsDb db, boolean force, boolean useLease, String expectedOld)
            throws IOException {
        String ref = "refs/heads/" + GitFiles.branch(branch);
        var adv = discover("git-receive-pack");
        String old = adv.refs.get(ref);
        if (useLease) {
            if (!Objects.equals(old, expectedOld)) {
                throw new RemoteException(STALE_LEASE, "Stale remote ref (force-with-lease): expected "
                        + Objects.toString(expectedOld, "<absent>") + ", found " + Objects.toString(old, "<absent>"));
            }
        } else if (!force && old != null && !new History(db).contains(tip, old)) {
            throw new RemoteException(NON_FAST_FORWARD, "Non-fast-forward push");
        }
        if (tip.equals(old)) return tip;
        if (!adv.capabilities.contains("report-status")) throw new RemoteException(PROTOCOL, "Remote cannot report push status");
        String baseline = old != null && db.contains(old) ? old : null;
        var needed = Reachable.difference(tip, baseline, db);
        Path body = Files.createTempFile("regit-push-", ".pack");
        try {
            try (var out = new BufferedOutputStream(Files.newOutputStream(body))) {
                packet(out, Objects.requireNonNullElse(old, ZERO) + " " + tip + " " + ref + "\0report-status\n");
                flushPacket(out);
                Pack.write(out, needed, db);
            }
            try (var in = rpc("git-receive-pack", null, body)) {
                verifyPushStatus(in, ref);
            }
            return tip;
        } finally { Files.deleteIfExists(body); }
    }

    void deleteBranch(String branch, boolean useLease, String expectedOld) throws IOException {
        String ref = "refs/heads/" + GitFiles.branch(branch);
        var adv = discover("git-receive-pack");
        String old = adv.refs.get(ref);
        if (old == null) throw new RemoteException(REJECTED, "Missing remote branch: " + branch);
        if (useLease && !old.equals(expectedOld)) {
            throw new RemoteException(STALE_LEASE, "Stale remote ref (force-with-lease): expected "
                    + Objects.toString(expectedOld, "<absent>") + ", found " + old);
        }
        if (!adv.capabilities.contains("report-status")) throw new RemoteException(PROTOCOL, "Remote cannot report push status");
        if (!adv.capabilities.contains("delete-refs")) throw new RemoteException(PROTOCOL, "Remote does not support branch deletion");
        var body = new ByteArrayOutputStream();
        packet(body, old + " " + ZERO + " " + ref + "\0report-status\n");
        flushPacket(body);
        try (var in = rpc("git-receive-pack", body.toByteArray(), null)) {
            verifyPushStatus(in, ref);
        }
    }

    private static void verifyPushStatus(InputStream in, String ref) throws IOException {
        String unpack = responsePacket(in);
        if (!"unpack ok".equals(unpack)) throw new RemoteException(REJECTED, "Remote unpack failed: " + unpack);
        String status = responsePacket(in);
        if (!("ok " + ref).equals(status)) throw new RemoteException(REJECTED, "Remote rejected push: " + status);
        if (responsePacket(in) != null) throw new RemoteException(PROTOCOL, "Unexpected ref status");
    }
}
