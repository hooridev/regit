package dev.hoori.regit;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** One recorded ref update, indexed newest first. An initial update has an all-zero old ID. */
public record ReflogEntry(int index, String oldId, String newId, Identity actor, String message) {
    public ReflogEntry {
        if (index < 0) throw new IllegalArgumentException("Negative reflog index");
        Objects.requireNonNull(oldId);
        Objects.requireNonNull(newId);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(message);
    }

    /** A stable revision expression for the recorded target even if the reflog subsequently grows. */
    public CommitRef target() { return CommitRef.of(newId); }

    static List<ReflogEntry> read(Path file) throws IOException {
        if (Files.notExists(file)) return List.of();
        var lines = Files.readAllLines(file);
        var entries = new ArrayList<ReflogEntry>(lines.size());
        for (String line : lines.reversed()) {
            if (line.isEmpty()) continue;
            var raw = parse(line);
            entries.add(new ReflogEntry(entries.size(), raw.oldId(), raw.newId(),
                    Identity.parse(raw.identityHeader()), raw.message()));
        }
        return List.copyOf(entries);
    }

    /** Keep the unparsed suffix so rewriting a stash log preserves its original spelling. */
    record Raw(String oldId, String newId, String rest, String identityHeader, String message) {}

    static Raw parse(String line) throws IOException {
        if (line.length() < 83 || line.charAt(40) != ' ' || line.charAt(81) != ' ')
            throw new IOException("Invalid reflog entry");
        String oldId = GitFiles.id(line.substring(0, 40));
        String newId = GitFiles.id(line.substring(41, 81));
        String rest = line.substring(82);
        int tab = rest.indexOf('\t');
        return new Raw(oldId, newId, rest, tab < 0 ? rest : rest.substring(0, tab),
                tab < 0 ? "" : rest.substring(tab + 1));
    }
}
