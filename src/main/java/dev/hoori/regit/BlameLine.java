package dev.hoori.regit;

import java.util.Objects;

/** One committed line. Line numbers are one-based and content includes its original line ending. */
public record BlameLine(int lineNumber, String content, Commit commit, String originalPath, int originalLine) {
    public BlameLine {
        if (lineNumber < 1 || originalLine < 1) throw new IllegalArgumentException("Expected positive line numbers");
        Objects.requireNonNull(content);
        Objects.requireNonNull(commit);
        Objects.requireNonNull(originalPath);
    }

    /** Author of the commit that introduced this line. */
    public Identity author() { return commit.author(); }
}
