import dev.hoori.regit.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;

/** Standalone JDK 25 workload for comparing two builds on the same machine. */
public class Workflows {
    private static final int WARMUP = 5, SAMPLES = 15;
    private static final Identity AUTHOR = new Identity("Dev", "dev@example.org",
            OffsetDateTime.parse("2025-03-01T11:22:33+01:00"));

    @FunctionalInterface interface Operation { int run() throws IOException; }

    private static void measure(String name, int expected, Operation operation) throws IOException {
        var times = new long[SAMPLES];
        for (int i = -WARMUP; i < SAMPLES; i++) {
            long start = System.nanoTime();
            int actual = operation.run();
            long elapsed = System.nanoTime() - start;
            if (actual != expected) throw new AssertionError(name + " returned " + actual + ", expected " + expected);
            if (i >= 0) times[i] = elapsed;
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT, "%-24s %9.3f ms%n", name, times[SAMPLES / 2] / 1e6);
    }

    public static void main(String[] args) throws IOException {
        int untracked = args.length > 0 ? Integer.parseInt(args[0]) : 1000;
        int commits = args.length > 1 ? Integer.parseInt(args[1]) : 250;
        if (untracked < 0 || commits < 1 || args.length > 2)
            throw new IllegalArgumentException("Expected [untracked >= 0] [commits >= 1]");
        Path root = Files.createTempDirectory("regit-bench-");
        try {
            var repo = Repository.init(root).withAuthor(AUTHOR);
            // Keep the developer's global excludes from changing the fixture.
            Files.writeString(repo.gitDir().resolve("config"), "\n[core]\n\texcludesFile = .git/info/exclude\n",
                    StandardOpenOption.APPEND);
            Path src = Files.createDirectory(root.resolve("src"));
            Path docs = Files.createDirectory(root.resolve("docs"));
            Path other = Files.createDirectory(root.resolve("other"));
            Files.writeString(docs.resolve("guide"), "guide\n");
            for (int i = 0; i < commits; i++) {
                Files.writeString(src.resolve("file"), "revision " + i + "\n");
                repo.stageAll();
                repo.commit("commit " + i + "\n");
            }
            for (int i = 0; i < untracked; i++) Files.writeString(other.resolve("file-" + i), "other\n");

            System.out.printf("JDK %s, %d untracked, %d commits, median of %d after %d warmups%n",
                    Runtime.version(), untracked, commits, SAMPLES, WARMUP);
            measure("stage(src, docs)", 0, () -> { repo.stage(src, docs); return 0; });
            measure("stageAll(src, docs)", 0, () -> { repo.stageAll(src, docs); return 0; });
            if (!repo.diffStaged().isEmpty()) throw new AssertionError("Unexpected staged change");
            measure("status()", untracked, () -> repo.status().untracked().size());
            measure("log(50)", Math.min(50, commits), () -> repo.log(50).size());
            measure("log()", commits, () -> repo.log().size());
        } finally {
            try (var files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
