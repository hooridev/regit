package dev.hoori.regit;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.hoori.regit.InteropTest.git;
import static org.junit.jupiter.api.Assertions.*;

class IgnoreTest {
    @TempDir Path root;

    private void write(String name, String text) throws IOException {
        Path path = root.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    @Test void rulesMatchNativeGitForStatusAndExplicitStaging() throws Exception {
        Repository repo = Repository.init(root, "main");
        write(".git/info/exclude", "*.local\n!override.tmp\n");
        write(".gitignore", String.join("\r\n", "\uFEFF# comment", "*.tmp", "!keep.tmp", "!keep.local",
                "/root-only", "output/", "closed/", "!closed/open", "generated/**/cache?.[ch]",
                "**/secrets/*.key", "folder/**", "data[!0-3]", "digit[[:digit:]]", "\\#literal",
                "\\!literal", "space\\ ", "trimmed  ", "byte??", "one?", ""));
        write("nested/.gitignore", "!nested.tmp\nkeep.tmp\n/special\n");
        write("closed/.gitignore", "!open\n");
        var candidates = List.of("skip.tmp", "keep.tmp", "keep.local", "ignored.local", "override.tmp",
                "root-only", "nested/root-only", "output/file", "nested/output/file", "other/output",
                "closed/open", "generated/cache1.h", "generated/a/b/cacheX.c", "generated/cache33.c",
                "secrets/root.key", "nested/secrets/agent.key", "nested/secrets/public", "folder/sub/file",
                "data9", "data2", "digit3", "digitA", "#literal", "!literal", "space ", "trimmed",
                "byteä", "oneä", "nested/nested.tmp", "nested/keep.tmp", "nested/special", "nested/sub/special");
        for (String path : candidates) write(path, path);

        // NUL-delimited Git output preserves spaces in file names.
        String nativePaths = git(root, "ls-files", "--others", "--exclude-standard", "-z");
        Set<String> expected = new HashSet<>(Arrays.asList(nativePaths.split("\u0000")));
        assertEquals(expected, repo.status().untracked());
        for (String name : candidates) {
            if (expected.contains(name)) repo.stage(name);
            else assertTrue(assertThrows(IOException.class, () -> repo.stage(name)).getMessage().contains(name));
        }
    }

    @Test void ignoredBatchWritesNeitherIndexNorBlobAndTrackedChangesStillStage() throws Exception {
        Repository repo = Repository.init(root, "main");
        write("private/tracked", "old");
        repo.stage("private/tracked");
        repo.commit("base\n", InteropTest.WHO, InteropTest.WHO);
        write(".gitignore", "/private/\n");
        write("private/tracked", "modified");
        write("private/new", "sensitive");
        write("public", "also new");
        assertEquals(Set.of(".gitignore", "public"), repo.status().untracked());
        assertEquals(Map.of("private/tracked", Status.Change.MODIFIED), repo.status().unstaged());

        Path index = root.resolve(".git/index");
        byte[] before = Files.readAllBytes(index);
        assertThrows(IOException.class, () -> repo.stage("public", "private/new"));
        assertArrayEquals(before, Files.readAllBytes(index));
        for (String name : List.of("public", "private/new")) {
            String hash = git(root, "hash-object", name);
            assertFalse(Files.exists(root.resolve(".git/objects/" + hash.substring(0, 2) + "/" + hash.substring(2))));
        }
        repo.stage("private/tracked");
        assertEquals(Status.Change.MODIFIED, repo.status().staged().get("private/tracked"));
        Files.delete(root.resolve("private/tracked"));
        repo.stage("private/tracked");
        assertEquals(Status.Change.DELETED, repo.status().staged().get("private/tracked"));
        write(".gitignore", "");
        repo.stage("private/new");
        assertEquals(Status.Change.ADDED, repo.status().staged().get("private/new"));
    }

    @Test void linkedWorktreeUsesOwnRulesAndCommonExcludeFile(@TempDir Path other) throws Exception {
        var repo = Repository.init(root, "main");
        write(".gitignore", "*.main\n");
        repo.stage(".gitignore");
        repo.commit("rules\n", InteropTest.WHO, InteropTest.WHO);
        repo.createBranch("agent");
        Path sibling = other.resolve("linked");
        var linked = repo.addWorktree(sibling, "agent");
        write(".git/info/exclude", "*.secret\n");
        Files.writeString(sibling.resolve(".gitignore"), "*.agent\n");
        for (String name : List.of("a.main", "a.agent", "a.secret")) {
            write(name, name);
            Files.writeString(sibling.resolve(name), name);
        }
        assertEquals(Set.of("a.agent"), repo.status().untracked());
        assertEquals(Set.of("a.main"), linked.status().untracked());
        assertThrows(IOException.class, () -> linked.stage("a.secret"));
    }

    private static void writeFile(Path dir, String name, String text) throws IOException {
        Path path = dir.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private static Set<String> gitIgnored(Path repoDir, Map<String, String> env) throws Exception {
        String out = git(repoDir, env, "ls-files", "--others", "--ignored", "--exclude-standard", "-z");
        return out.isEmpty() ? Set.of() : new HashSet<>(Arrays.asList(out.split("\u0000")));
    }

    private static Set<String> regitIgnored(Path repoDir, Map<String, String> env, List<String> candidates) throws IOException {
        var rules = new IgnoreRules(Layout.open(repoDir), env);
        var ignored = new HashSet<String>();
        for (String name : candidates) {
            Path file = repoDir.resolve(name);
            if (rules.excludes(file, Files.isDirectory(file))) ignored.add(name);
        }
        return ignored;
    }

    @Test void globalExcludesDefaultXdgHomeFallbackAndMissing(@TempDir Path envDir) throws Exception {
        Repository.init(root, "main");
        var candidates = List.of(".DS_Store", "keep.txt", "sub/a.bak", "top-only", "sub/top-only", "dir/file");
        for (String path : candidates) write(path, path);

        Path home = envDir.resolve("home");
        Path xdg = envDir.resolve("xdg");
        writeFile(home, ".config/git/ignore", "*.bak\n/top-only\n");
        writeFile(xdg, "git/ignore", ".DS_Store\ndir/\n");

        // XDG_CONFIG_HOME takes precedence over $HOME/.config/git/ignore
        Map<String, String> xdgEnv = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", xdg.toString());
        assertEquals(gitIgnored(root, xdgEnv), regitIgnored(root, xdgEnv, candidates));
        assertEquals(Set.of(".DS_Store", "dir/file"), regitIgnored(root, xdgEnv, candidates));

        // Empty or unset XDG_CONFIG_HOME falls back to $HOME/.config/git/ignore
        Map<String, String> emptyXdgEnv = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", "");
        assertEquals(gitIgnored(root, emptyXdgEnv), regitIgnored(root, emptyXdgEnv, candidates));
        assertEquals(Set.of("sub/a.bak", "top-only"), regitIgnored(root, emptyXdgEnv, candidates));
        assertEquals(Set.of("sub/a.bak", "top-only"), regitIgnored(root, Map.of("HOME", home.toString()), candidates));

        // Missing global excludes file is not an error
        Map<String, String> missingEnv = Map.of("HOME", envDir.resolve("missing-home").toString(), "XDG_CONFIG_HOME", "");
        assertEquals(gitIgnored(root, missingEnv), regitIgnored(root, missingEnv, candidates));
        assertEquals(Set.of(), regitIgnored(root, missingEnv, candidates));
    }

    @Test void unreadableGlobalFilesAndNonUtf8CommentsDoNotStopRepositoryRules(@TempDir Path envDir) throws Exception {
        Repository.init(root, "main");
        var candidates = List.of("a.tmp", "b.log", "c.bak", "keep.txt");
        for (String path : candidates) write(path, path);
        write(".gitignore", "*.tmp\n");
        Path home = envDir.resolve("home");

        // A Latin-1 comment is skipped before decoding; the pattern after it still applies
        writeFile(home, ".config/git/ignore", "");
        Files.write(home.resolve(".config/git/ignore"), new byte[] {'#', ' ', 'c', 'a', 'f', (byte) 0xE9, '\n', '*', '.', 'l', 'o', 'g', '\n'});
        Map<String, String> env = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", "");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of("a.tmp", "b.log"), regitIgnored(root, env, candidates));

        // A Latin-1 comment in ~/.gitconfig does not stop a repository core.excludesFile
        Path latin1 = envDir.resolve("latin1-home");
        Files.createDirectories(latin1);
        Files.write(latin1.resolve(".gitconfig"), new byte[] {'#', ' ', 'M', (byte) 0xFC, 'l', 'l', 'e', 'r', '\n'});
        git(root, "config", "core.excludesFile", "latin1.ignore");
        write("latin1.ignore", "*.bak\n");
        var latin1Env = Map.of("HOME", latin1.toString(), "XDG_CONFIG_HOME", "", "GIT_CONFIG_GLOBAL", latin1.resolve(".gitconfig").toString());
        assertEquals(gitIgnored(root, latin1Env), regitIgnored(root, latin1Env, candidates));
        git(root, "config", "--unset", "core.excludesFile");

        // A repository config the writers cannot parse still makes open fail up front
        Path local = root.resolve(".git/config");
        byte[] before = Files.readAllBytes(local);
        Files.write(local, new byte[] {'#', ' ', (byte) 0xFC, '\n'}, StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> Repository.open(root));
        Files.write(local, before);

        // An unreadable global excludes file and an unreadable ~/.gitconfig are skipped, as Git does
        Path ignore = home.resolve(".config/git/ignore");
        Path gitconfig = Files.writeString(home.resolve(".gitconfig"), "[core]\n\texcludesFile = ~/other\n");
        Files.setPosixFilePermissions(ignore, Set.of());
        Files.setPosixFilePermissions(gitconfig, Set.of());
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(ignore), "running as root");
        try {
            git(root, "config", "core.excludesFile", "local.ignore");
            write("local.ignore", "*.bak\n");
            var unreadableEnv = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", "", "GIT_CONFIG_GLOBAL", gitconfig.toString());
            assertEquals(Set.of("a.tmp", "c.bak"), regitIgnored(root, unreadableEnv, candidates));
            git(root, "config", "--unset", "core.excludesFile");
            assertEquals(Set.of("a.tmp"), regitIgnored(root, unreadableEnv, candidates));
        } finally {
            Files.setPosixFilePermissions(ignore, Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            Files.setPosixFilePermissions(gitconfig, Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
        }
    }

    @Test void coreExcludesFileTildeRelativeIncludeSymlinkMissingAndEmpty(@TempDir Path envDir) throws Exception {
        Repository.init(root, "main");
        var candidates = List.of("a.tmp", "b.log", "c.sym", "keep.txt");
        for (String path : candidates) write(path, path);

        Path home = envDir.resolve("home");
        Path gitconfig = home.resolve(".gitconfig");
        // Default file ignores keep.txt; any configured core.excludesFile must override it
        writeFile(home, ".config/git/ignore", "keep.txt\n");
        Map<String, String> env = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", "",
                "GIT_CONFIG_GLOBAL", gitconfig.toString());

        // core.excludesFile with ~/ expansion via an included config file
        writeFile(home, "extra.cfg", "[core]\n\texcludesFile = ~/my-ignore\n");
        writeFile(home, "my-ignore", "*.tmp\n");
        writeFile(home, ".gitconfig", "[include]\n\tpath = extra.cfg\n");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of("a.tmp"), regitIgnored(root, env, candidates));

        // Relative core.excludesFile resolves against the worktree root
        write("rules/custom.ignore", "*.log\n");
        writeFile(home, ".gitconfig", "[core]\n\texcludesFile = rules/custom.ignore\n");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of("b.log"), regitIgnored(root, env, candidates));

        // Symlinked global excludes file is followed, as Git does
        Path realIgnore = envDir.resolve("real-ignore");
        Files.writeString(realIgnore, "*.sym\n");
        Files.createSymbolicLink(home.resolve("sym-ignore"), realIgnore);
        writeFile(home, ".gitconfig", "[core]\n\texcludesFile = ~/sym-ignore\n");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of("c.sym"), regitIgnored(root, env, candidates));

        // Missing core.excludesFile is not an error and does not fall back to ~/.config/git/ignore
        writeFile(home, ".gitconfig", "[core]\n\texcludesFile = ~/does-not-exist\n");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of(), regitIgnored(root, env, candidates));

        // Empty core.excludesFile disables global excludes without falling back
        writeFile(home, ".gitconfig", "[core]\n\texcludesFile =\n");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of(), regitIgnored(root, env, candidates));
    }

    @Test void globalExcludesHasLowestPrecedenceBelowInfoExcludeAndGitignore(@TempDir Path envDir) throws Exception {
        Repository.init(root, "main");
        Path home = envDir.resolve("home");
        writeFile(home, ".config/git/ignore", "*.glob\n!fail.info\n!fail.gi\n");
        write(".git/info/exclude", "*.info\n!info-keep.glob\n");
        write(".gitignore", "*.gi\n!gi-keep.glob\n");
        write("sub/.gitignore", "!sub-keep.glob\n");

        var candidates = List.of("drop.glob", "info-keep.glob", "gi-keep.glob",
                "sub/drop.glob", "sub/sub-keep.glob", "fail.info", "fail.gi", "plain.txt");
        for (String path : candidates) write(path, path);

        Map<String, String> env = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", "");
        assertEquals(gitIgnored(root, env), regitIgnored(root, env, candidates));
        assertEquals(Set.of("drop.glob", "sub/drop.glob", "fail.info", "fail.gi"), regitIgnored(root, env, candidates));
    }

    @Test void statusIgnoredFilesAndStagingHonorGlobalExcludes(@TempDir Path envDir) throws Exception {
        Repository repo = Repository.init(root, "main");
        Path globalIgnore = envDir.resolve("global.ignore");
        Files.writeString(globalIgnore, "*.ds\nidea/\n");
        git(root, "config", "core.excludesFile", globalIgnore.toString());

        write("app.java", "class App {}\n");
        write("a.ds", "ds");
        write("sub/b.ds", "ds");
        write("idea/workspace.xml", "<project/>");

        assertEquals(Set.of("app.java"), repo.status().untracked());
        assertEquals(gitIgnored(root, Map.of()), repo.ignoredFiles());
        assertEquals(Set.of("a.ds", "idea/workspace.xml", "sub/b.ds"), repo.ignoredFiles());
        assertTrue(assertThrows(IOException.class, () -> repo.stage("a.ds")).getMessage().contains("a.ds"));
        assertTrue(assertThrows(IOException.class, () -> repo.stage("idea/workspace.xml")).getMessage().contains("idea/workspace.xml"));

        repo.stageAll();
        assertEquals(Set.of("app.java"), repo.status().staged().keySet());
        assertTrue(repo.status().untracked().isEmpty());
        assertEquals("A  app.java\n!! a.ds\n!! idea/workspace.xml\n!! sub/b.ds",
                git(root, "status", "--porcelain", "--ignored", "-uall"));
    }
}
