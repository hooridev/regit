package dev.hoori.regit;

import java.util.Objects;

/**
 * Upstream tracking for a local branch ({@code git status -sb}, {@code branch -vv}).
 * When the configured remote-tracking ref is missing, {@code gone} is true and both counts are zero.
 */
public record BranchTracking(RemoteBranch upstream, int ahead, int behind, boolean gone) {
    public BranchTracking(RemoteBranch upstream, int ahead, int behind) {
        this(upstream, ahead, behind, false);
    }

    public BranchTracking {
        Objects.requireNonNull(upstream, "upstream");
    }

    /** Format matching Git's short status/branch tracking bracket, e.g. {@code "[ahead 2, behind 1]"}. */
    public String formatShort() {
        if (gone) return "[gone]";
        if (ahead == 0 && behind == 0) return "";
        if (ahead > 0 && behind > 0) return "[ahead " + ahead + ", behind " + behind + "]";
        return ahead > 0 ? "[ahead " + ahead + "]" : "[behind " + behind + "]";
    }
}
