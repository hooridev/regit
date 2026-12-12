package dev.hoori.regit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.InteropTest.*;
import static org.junit.jupiter.api.Assertions.*;

class ErgonomicsTest {
    @TempDir Path tmp;

    private static void writeFile(Path dir, String rel, String content) throws IOException {
        Path file = dir.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @Test void withAuthorInitDefaultsIsCleanAndZeroPlaceholderMergeRebasePull() throws Exception {
        // Default branch "main" via init(Path) & initBare(Path)
        Path bare = tmp.resolve("central.git");
        Repository.initBare(bare);

        Path dirA = tmp.resolve("repo-a");
        Repository repo = Repository.init(dirA);
        assertEquals("main", repo.branch());
        assertTrue(repo.isClean());
        assertTrue(repo.status().isClean());

        // Calling zero-Identity mutation without withAuthor throws IllegalStateException
        writeFile(dirA, "README.md", "v1\n");
        repo.stageAll();
        assertFalse(repo.isClean());
        assertThrows(IllegalStateException.class, () -> repo.commit("missing author\n"));

        // Configure default author via withAuthor(name, email) & Identity.now
        Identity now = Identity.now("Alix", "alix@example.org");
        assertEquals("Alix", now.name());
        assertEquals(0, now.when().getNano());

        Repository authored = repo.withAuthor("Alix", "alix@example.org");
        Commit c1 = authored.commit("feat: initial\n");
        assertEquals("Alix", c1.author().name());
        assertEquals("Alix", c1.committer().name());
        assertTrue(authored.isClean());
        assertEquals(c1, authored.getCommit("HEAD"));
        assertEquals(c1, authored.getCommit(authored.currentBranch()));

        // Linked worktree inherits withAuthor automatically!
        Path wtDir = tmp.resolve("wt-docs");
        Repository agent = authored.addWorktreeNewBranch(wtDir, "agent/docs");
        writeFile(wtDir, "GUIDE.md", "# Guide\n");
        agent.stageAll();
        Commit docCommit = agent.commit("docs: add guide\n");
        assertEquals("Alix", docCommit.author().name());

        // Merge without explicit message or MergeOptions.defaults()
        MergeResult merged = authored.merge(agent);
        assertEquals(MergeResult.Status.FAST_FORWARD, merged.status());
        assertEquals(docCommit, merged.commit().orElseThrow());
        authored.removeWorktree(agent);
        authored.deleteBranch("agent/docs");

        // --no-commit concluded cleanly via commitMerge() without passing null!
        Branch side = authored.checkoutNewBranch("side", c1);
        writeFile(dirA, "side.txt", "side\n");
        authored.stageAll();
        Commit sideCommit = authored.commit("feat: side\n");
        authored.switchBranch("main");

        MergeResult staged = authored.merge(side, MergeOptions.defaults().noCommit());
        assertEquals(MergeResult.Status.STAGED_NO_COMMIT, staged.status());
        Commit mergeCommit = authored.commitMerge();
        assertEquals(List.of(docCommit.id(), sideCommit.id()), mergeCommit.parents());
        assertFalse(authored.isMergeInProgress());

        // Push & pull with Remote + default author + --ff-only without empty message ""
        Remote origin = authored.addRemote("origin", bare);
        authored.push(origin, PushOptions.defaults().setUpstream());

        // Push a branch directly via push(Remote, Branch)
        authored.push(origin, side);
        assertTrue(Repository.open(bare).branches().contains("side"));

        // Second clone pulls cleanly via pull(Remote) and pull(Remote, MergeOptions)
        Path dirB = tmp.resolve("repo-b");
        Repository repoB = Repository.init(dirB).withAuthor("Bob", "bob@example.org");
        Remote originB = repoB.addRemote("origin", bare);
        MergeResult pulled = repoB.pull(originB, MergeOptions.defaults().fastForwardOnly());
        assertEquals(MergeResult.Status.FAST_FORWARD, pulled.status());
        assertEquals(mergeCommit.id(), repoB.head().orElseThrow());
        assertEquals("# Guide\n", Files.readString(dirB.resolve("GUIDE.md")));

        // Rebase onto RemoteBranch without explicit Identity or RebaseOptions.defaults()
        Branch topicB = repoB.checkoutNewBranch("topic", c1);
        writeFile(dirB, "topic.txt", "topic\n");
        repoB.stageAll();
        repoB.commit("feat: topic\n");
        RebaseResult rebased = repoB.rebase(repoB.remoteBranch("origin", "main"));
        assertEquals(RebaseResult.Status.COMPLETED, rebased.status());
        assertEquals(mergeCommit.id(), repoB.getCommit("HEAD~1").id());

        git(dirA, "fsck", "--strict");
        git(dirB, "fsck", "--strict");
    }

    @Test void configLookupAndConfiguredIdentityPrecedence() throws Exception {
        Path home = tmp.resolve("home");
        Path xdg = tmp.resolve("xdg");
        Path repoDir = tmp.resolve("cfg-repo");
        Repository repo = Repository.init(repoDir);
        Path localConfig = repo.commonDir().resolve("config");

        Map<String, String> emptyEnv = Map.of();
        Map<String, String> homeEnv = Map.of("HOME", home.toString());
        Map<String, String> xdgEnv = Map.of("HOME", home.toString(), "XDG_CONFIG_HOME", xdg.toString());

        // Missing config and unset HOME -> Optional.empty() without reading host ~/.gitconfig
        assertEquals(Optional.empty(), repo.config("user.name", emptyEnv));
        assertEquals(Optional.empty(), repo.configuredIdentity(emptyEnv));
        assertEquals(Optional.empty(), repo.configuredIdentity(homeEnv));

        // Invalid dotted keys are rejected
        assertThrows(IllegalArgumentException.class, () -> repo.config("user", emptyEnv));
        assertThrows(IllegalArgumentException.class, () -> repo.config(".name", emptyEnv));
        assertThrows(IllegalArgumentException.class, () -> repo.config("user.", emptyEnv));

        // Fallback XDG path ($HOME/.config/git/config): partial identity returns empty
        writeFile(home, ".config/git/config", "[user]\n\tname = Xdg Default\n");
        assertEquals(Optional.of("Xdg Default"), repo.config("user.name", homeEnv));
        assertEquals(Optional.empty(), repo.configuredIdentity(homeEnv));
        writeFile(home, ".config/git/config", "[user]\n\tname = Xdg Default\n\temail =\n");
        assertEquals(Optional.empty(), repo.configuredIdentity(homeEnv));

        // Explicit XDG_CONFIG_HOME overrides default $HOME/.config/git/config
        writeFile(xdg, "git/config", "[user]\n\tname = Xdg Explicit\n\temail = xdg@example.org\n");
        Identity fromXdg = repo.configuredIdentity(xdgEnv).orElseThrow();
        assertEquals("Xdg Explicit", fromXdg.name());
        assertEquals("xdg@example.org", fromXdg.email());

        // ~/.gitconfig overrides XDG; values from different files combine cleanly
        writeFile(home, ".gitconfig", "[user]\n\tname = Global User\n");
        Identity combined = repo.configuredIdentity(xdgEnv).orElseThrow();
        assertEquals("Global User", combined.name());
        assertEquals("xdg@example.org", combined.email());

        writeFile(home, ".gitconfig", "[user]\n\tname = Global User\n\temail = global@example.org\n");
        Identity fromGitconfig = repo.configuredIdentity(xdgEnv).orElseThrow();
        assertEquals("Global User", fromGitconfig.name());
        assertEquals("global@example.org", fromGitconfig.email());

        // Local <commonDir>/config overrides global; commits still require explicit withAuthor
        String baseConfig = Files.readString(localConfig);
        Files.writeString(localConfig, baseConfig + """
                [user]
                \tname = "Local #1" ; inline comment
                \temail = local@example.org
                [url "https://git.example.com/"]
                \tinsteadOf = gh:
                """);
        Identity fromLocal = repo.configuredIdentity(xdgEnv).orElseThrow();
        assertEquals("Local #1", fromLocal.name());
        assertEquals("local@example.org", fromLocal.email());
        assertEquals(Optional.of("Local #1"), repo.config("USER.NAME", xdgEnv));

        writeFile(repoDir, "a.txt", "hello\n");
        repo.stageAll();
        assertThrows(IllegalStateException.class, () -> repo.commit("must not auto-use config\n"));

        // Subsection lookups (including dots in subsection and case-sensitive subsection match)
        repo.addRemote("origin", "https://example.org/org/repo.git");
        assertEquals(Optional.of("https://example.org/org/repo.git"), repo.config("remote.origin.url", emptyEnv));
        assertEquals(Optional.empty(), repo.config("remote.Origin.url", emptyEnv));
        assertEquals(Optional.of("gh:"), repo.config("url.https://git.example.com/.insteadOf", emptyEnv));

        // Invalid configured value throws as Identity does
        Path badDir = tmp.resolve("bad-identity");
        Repository badRepo = Repository.init(badDir);
        Files.writeString(badRepo.commonDir().resolve("config"),
                Files.readString(badRepo.commonDir().resolve("config")) + "[user]\n\tname = Bad <Name>\n\temail = a@b.c\n");
        assertThrows(IllegalArgumentException.class, () -> badRepo.configuredIdentity(emptyEnv));
    }

    @Test void configValuesFollowGitSyntax() throws Exception {
        Path home = tmp.resolve("syntax-home");
        Map<String, String> env = Map.of("HOME", home.toString());
        Path dir = tmp.resolve("syntax-repo");
        Repository repo = Repository.init(dir);

        // A ']' inside a quoted subsection (IPv6 URL rewrite) does not end the section header
        writeFile(home, ".gitconfig", "[url \"ssh://git@[2001:db8::1]/\"]\n\tinsteadOf = v6:\n");
        assertEquals(Optional.of("v6:"), repo.config("url.ssh://git@[2001:db8::1]/.insteadOf", env));

        // Values written by native git decode back to what was set
        git(dir, "config", "user.name", "Sam \"Ace\" Example");
        git(dir, "config", "user.email", "  sam@example.org #1");
        Identity sam = repo.configuredIdentity(env).orElseThrow();
        assertEquals("Sam \"Ace\" Example", sam.name());
        assertEquals(Optional.of("  sam@example.org #1"), repo.config("user.email", env));

        // A valueless entry is not an email (git rejects it too)
        Files.writeString(repo.commonDir().resolve("config"),
                Files.readString(repo.commonDir().resolve("config")) + "[user]\n\temail\n");
        assertEquals(Optional.of(""), repo.config("user.email", env));
        assertEquals(Optional.empty(), repo.configuredIdentity(env));

        // URLs regit writes read back unchanged, in regit and in git
        String url = "C:\\repos\\x #1;y";
        repo.addRemote("win", url);
        assertEquals(Optional.of(url), repo.config("remote.win.url", env));
        assertEquals(url, repo.remote("win").url());
        assertEquals(url, git(dir, "config", "remote.win.url").strip());

        // URLs older regit versions wrote without escaping still read back unchanged
        Files.writeString(repo.commonDir().resolve("config"),
                Files.readString(repo.commonDir().resolve("config")) + "[remote \"legacy\"]\n\turl = C:\\repos\\x\n");
        assertEquals("C:\\repos\\x", repo.remote("legacy").url());
    }

    @Test void configLookupInLinkedWorktreeAndWorktreeConfigExtension() throws Exception {
        Path home = tmp.resolve("wt-home");
        Map<String, String> env = Map.of("HOME", home.toString());
        writeFile(home, ".gitconfig", "[user]\n\tname = Global\n\temail = global@example.org\n");

        Path mainDir = tmp.resolve("wt-main");
        Repository main = Repository.init(mainDir).withAuthor("Init", "init@example.org");
        writeFile(mainDir, "file.txt", "v1\n");
        main.stageAll();
        main.commit("init\n");

        Path commonConfig = main.commonDir().resolve("config");
        String initialConfig = Files.readString(commonConfig);
        Files.writeString(commonConfig, initialConfig + "[user]\n\tname = Repo Common\n");

        Path linkedDir = tmp.resolve("wt-linked");
        Repository linked = main.addWorktreeNewBranch(linkedDir, "feature");

        // Linked worktree reads <commonDir>/config and falls back to global for unset keys
        Identity linkedIdentity = linked.configuredIdentity(env).orElseThrow();
        assertEquals("Repo Common", linkedIdentity.name());
        assertEquals("global@example.org", linkedIdentity.email());

        // config.worktree is ignored unless extensions.worktreeConfig = true in common config
        Path wtConfig = linked.gitDir().resolve("config.worktree");
        Files.writeString(wtConfig, "[user]\n\tname = Worktree Local\n\temail = wt@example.org\n");
        assertEquals("Repo Common", linked.configuredIdentity(env).orElseThrow().name());
        assertEquals("global@example.org", linked.configuredIdentity(env).orElseThrow().email());

        // Enabling extensions.worktreeConfig in common config activates config.worktree for that worktree only
        Files.writeString(commonConfig, initialConfig + """
                [extensions]
                \tworktreeConfig = true
                [user]
                \tname = Repo Common
                """);
        Identity wtIdentity = linked.configuredIdentity(env).orElseThrow();
        assertEquals("Worktree Local", wtIdentity.name());
        assertEquals("wt@example.org", wtIdentity.email());

        // Main worktree still uses common + global since its own config.worktree does not exist
        Identity mainIdentity = main.configuredIdentity(env).orElseThrow();
        assertEquals("Repo Common", mainIdentity.name());
        assertEquals("global@example.org", mainIdentity.email());
    }

    private static Optional<String> gitConfigGet(Path dir, Map<String, String> env, String key) throws Exception {
        var pb = new ProcessBuilder("git", "-C", dir.toString(), "config", "--get", key).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("GIT_")); // no inherited GIT_DIR, GIT_CONFIG_*, ...
        pb.environment().remove("XDG_CONFIG_HOME");
        pb.environment().putAll(Map.of("GIT_CONFIG_NOSYSTEM", "1", "LC_ALL", "C"));
        pb.environment().putAll(env);
        var p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code == 1) return Optional.empty();
        assertEquals(0, code, () -> "git config --get " + key + " failed (" + code + "):\n" + out);
        return Optional.of(out.endsWith("\n") ? out.substring(0, out.length() - 1) : out);
    }

    @Test void configIncludesRelativeTildePositionAndMissing() throws Exception {
        Path home = tmp.resolve("inc-home");
        Map<String, String> env = Map.of("HOME", home.toString());
        Path repoDir = tmp.resolve("inc-repo");
        Repository repo = Repository.init(repoDir);

        // Position semantics, relative path, nested relative path, tilde path, multiple paths, missing file
        writeFile(home, ".gitconfig", """
                [user]
                \tname = Before
                \temail = before@example.org
                [custom]
                \tfirst = from-root
                \tsecond = from-root
                [include]
                \tpath = sub/a.cfg
                \tpath = ~/tilde.cfg
                \tpath = missing.cfg
                [user]
                \tname = After
                """);
        writeFile(home, "sub/a.cfg", """
                [user]
                \tname = FromA
                \temail = a@example.org
                [custom]
                \tfirst = from-a
                [include]
                \tpath = nested/b.cfg
                """);
        writeFile(home, "sub/nested/b.cfg", """
                [custom]
                \tsecond = from-nested-b
                \tonlyNested = yes
                """);
        writeFile(home, "tilde.cfg", """
                [user]
                \temail = tilde@example.org
                [custom]
                \tfromTilde = expanded
                """);

        for (String key : List.of("user.name", "user.email", "custom.first", "custom.second",
                "custom.onlyNested", "custom.fromTilde", "custom.absent")) {
            assertEquals(gitConfigGet(repoDir, env, key), repo.config(key, env), key);
        }
        assertEquals(Optional.of("After"), repo.config("user.name", env));
        assertEquals(Optional.of("tilde@example.org"), repo.config("user.email", env));
        assertEquals(Optional.of("from-a"), repo.config("custom.first", env));
        assertEquals(Optional.of("from-nested-b"), repo.config("custom.second", env));
        assertEquals(Optional.of("expanded"), repo.config("custom.fromTilde", env));
        Identity id = repo.configuredIdentity(env).orElseThrow();
        assertEquals("After", id.name());
        assertEquals("tilde@example.org", id.email());

        // Local repo config and config.worktree both follow includes (extensions.worktreeConfig itself is read directly)
        writeFile(repo.commonDir(), "local-extra.cfg", "[custom]\n\tlocalInc = yes\n");
        Files.writeString(repo.commonDir().resolve("config"),
                Files.readString(repo.commonDir().resolve("config"))
                        + "[extensions]\n\tworktreeConfig = true\n[include]\n\tpath = local-extra.cfg\n");
        writeFile(repo.gitDir(), "wt-extra.cfg", "[custom]\n\twtInc = from-wt-inc\n");
        writeFile(repo.gitDir(), "config.worktree", "[include]\n\tpath = wt-extra.cfg\n");

        assertEquals(gitConfigGet(repoDir, env, "custom.localInc"), repo.config("custom.localInc", env));
        assertEquals(Optional.of("yes"), repo.config("custom.localInc", env));
        assertEquals(gitConfigGet(repoDir, env, "custom.wtInc"), repo.config("custom.wtInc", env));
        assertEquals(Optional.of("from-wt-inc"), repo.config("custom.wtInc", env));
    }

    @Test void configIncludeIfGitdirOnbranchAndUnknown() throws Exception {
        Path home = tmp.resolve("if-home");
        Map<String, String> env = Map.of("HOME", home.toString());
        Path workRepoDir = home.resolve("work/MyRepo");
        Path personalRepoDir = home.resolve("personal/Other");
        Repository workRepo = Repository.init(workRepoDir).withAuthor("Init", "init@example.org");
        Repository personalRepo = Repository.init(personalRepoDir);

        writeFile(home, "work.cfg", "[user]\n\tname = Work User\n\temail = work@corp.example\n");
        writeFile(home, "dotrel.cfg", "[flag]\n\tdotrel = yes\n");
        writeFile(home, "bare-rel.cfg", "[flag]\n\tbarerel = yes\n");
        writeFile(home, "cs-miss.cfg", "[flag]\n\tcsmiss = yes\n");
        writeFile(home, "ci-hit.cfg", "[flag]\n\tcihit = yes\n");
        writeFile(home, "exact-git-slash.cfg", "[flag]\n\tgitslash = yes\n");
        writeFile(home, "on-main.cfg", "[flag]\n\tbranch = main\n");
        writeFile(home, "on-feat-prefix.cfg", "[flag]\n\tfeatprefix = yes\n");
        writeFile(home, "on-feat-star.cfg", "[flag]\n\tfeatstar = yes\n");
        writeFile(home, "on-any.cfg", "[flag]\n\tanybranch = yes\n");
        writeFile(home, "unsupported.cfg", "[flag]\n\tunsupported = yes\n");

        writeFile(home, ".gitconfig", """
                [user]
                \tname = Default User
                \temail = default@example.org
                [includeIf "gitdir:~/work/"]
                \tpath = work.cfg
                [includeIf "gitdir:./work/"]
                \tpath = dotrel.cfg
                [includeIf "gitdir:MyRepo/"]
                \tpath = bare-rel.cfg
                [includeIf "gitdir:myrepo/"]
                \tpath = cs-miss.cfg
                [includeIf "gitdir/i:myrepo/"]
                \tpath = ci-hit.cfg
                [includeIf "gitdir:~/work/MyRepo/.git/"]
                \tpath = exact-git-slash.cfg
                [includeIf "onbranch:main"]
                \tpath = on-main.cfg
                [includeIf "onbranch:feature/"]
                \tpath = on-feat-prefix.cfg
                [includeIf "onbranch:feature/*"]
                \tpath = on-feat-star.cfg
                [includeIf "onbranch:**"]
                \tpath = on-any.cfg
                [includeIf "hasconfig:remote.*.url:https://example.org/**"]
                \tpath = unsupported.cfg
                [includeIf "unknown:anything"]
                \tpath = unsupported.cfg
                [includeIf "malformed-without-colon"]
                \tpath = unsupported.cfg
                """);

        // Unborn "main" branch in workRepo matches gitdir, gitdir/i, and onbranch:main
        List<String> keys = List.of("user.name", "user.email", "flag.dotrel", "flag.barerel",
                "flag.csmiss", "flag.cihit", "flag.gitslash", "flag.branch",
                "flag.featprefix", "flag.featstar", "flag.anybranch", "flag.unsupported");
        for (String key : keys) {
            assertEquals(gitConfigGet(workRepoDir, env, key), workRepo.config(key, env), "workRepo " + key);
            assertEquals(gitConfigGet(personalRepoDir, env, key), personalRepo.config(key, env), "personalRepo " + key);
        }
        assertEquals("Work User", workRepo.configuredIdentity(env).orElseThrow().name());
        assertEquals("Default User", personalRepo.configuredIdentity(env).orElseThrow().name());
        assertEquals(Optional.empty(), workRepo.config("flag.csmiss", env));
        assertEquals(Optional.of("yes"), workRepo.config("flag.cihit", env));
        assertEquals(Optional.empty(), workRepo.config("flag.gitslash", env));
        assertEquals(Optional.of("main"), workRepo.config("flag.branch", env));
        assertEquals(Optional.empty(), workRepo.config("flag.unsupported", env));

        // Linked worktree on nested branch: gitdir is .git/worktrees/<name> (matches .git/!), onbranch matches prefix not single *
        writeFile(workRepoDir, "f.txt", "v1\n");
        workRepo.stageAll();
        Commit c1 = workRepo.commit("init\n");
        Path wtDir = tmp.resolve("wt-outside-work");
        Repository wt = workRepo.addWorktreeNewBranch(wtDir, "feature/ui/nav");
        for (String key : keys) {
            assertEquals(gitConfigGet(wtDir, env, key), wt.config(key, env), "wt " + key);
        }
        assertEquals(Optional.of("yes"), wt.config("flag.gitslash", env));
        assertEquals(Optional.of("yes"), wt.config("flag.featprefix", env));
        assertEquals(Optional.empty(), wt.config("flag.featstar", env));
        assertEquals(Optional.empty(), wt.config("flag.branch", env));

        // Detached HEAD matches no onbranch condition
        Files.writeString(workRepo.gitDir().resolve("HEAD"), c1.id() + "\n");
        assertEquals(gitConfigGet(workRepoDir, env, "flag.anybranch"), workRepo.config("flag.anybranch", env));
        assertEquals(Optional.empty(), workRepo.config("flag.anybranch", env));
        assertEquals(Optional.empty(), workRepo.config("flag.branch", env));
    }

    @Test void configIncludeDepthLimitAndCycles() throws Exception {
        Path repoDir = tmp.resolve("depth-repo");
        Repository repo = Repository.init(repoDir);

        // Depth 10 succeeds (matches Git's MAX_INCLUDE_DEPTH = 10)
        Path home10 = tmp.resolve("home-depth-10");
        Map<String, String> env10 = Map.of("HOME", home10.toString());
        writeFile(home10, ".gitconfig", "[include]\n\tpath = f1.cfg\n");
        for (int i = 1; i < 10; i++) {
            writeFile(home10, "f" + i + ".cfg", "[include]\n\tpath = f" + (i + 1) + ".cfg\n");
        }
        writeFile(home10, "f10.cfg", "[depth]\n\tval = ok-at-10\n");
        assertEquals(gitConfigGet(repoDir, env10, "depth.val"), repo.config("depth.val", env10));
        assertEquals(Optional.of("ok-at-10"), repo.config("depth.val", env10));

        // Depth 11 fails with IOException
        Path home11 = tmp.resolve("home-depth-11");
        Map<String, String> env11 = Map.of("HOME", home11.toString());
        writeFile(home11, ".gitconfig", "[include]\n\tpath = f1.cfg\n");
        for (int i = 1; i <= 10; i++) {
            writeFile(home11, "f" + i + ".cfg", "[include]\n\tpath = f" + (i + 1) + ".cfg\n");
        }
        writeFile(home11, "f11.cfg", "[depth]\n\tval = too-deep\n");
        IOException tooDeep = assertThrows(IOException.class, () -> repo.config("depth.val", env11));
        assertTrue(tooDeep.getMessage().toLowerCase(Locale.ROOT).contains("depth"), tooDeep.getMessage());

        // Self-cycle and indirect cycle fail with IOException
        Path homeSelf = tmp.resolve("home-self-cycle");
        writeFile(homeSelf, ".gitconfig", "[include]\n\tpath = .gitconfig\n");
        assertThrows(IOException.class, () -> repo.config("a.b", Map.of("HOME", homeSelf.toString())));

        Path homeCycle = tmp.resolve("home-cycle");
        writeFile(homeCycle, ".gitconfig", "[include]\n\tpath = a.cfg\n");
        writeFile(homeCycle, "a.cfg", "[include]\n\tpath = b.cfg\n");
        writeFile(homeCycle, "b.cfg", "[include]\n\tpath = a.cfg\n");
        assertThrows(IOException.class, () -> repo.config("a.b", Map.of("HOME", homeCycle.toString())));
    }

    @Test void configMatchesGitOnHeaderLineEntriesSymlinkedConfigAndValueWhitespace() throws Exception {
        Path home = tmp.resolve("edge-home");
        Map<String, String> env = Map.of("HOME", home.toString());
        Path repoDir = home.resolve("work/repo");
        Repository repo = Repository.init(repoDir);

        // ~/.gitconfig is a symlink into dotfiles/: Git resolves ./ against the real directory of the file
        writeFile(home, "dotfiles/gitconfig", """
                [include] path = header.cfg
                [includeIf "gitdir:./"]
                \tpath = beside-target.cfg
                [includeIf "gitdir:~/work/"] path = ~/work.cfg
                [value]
                \tspaced = a  \\
                # not a comment
                \ttabbed = x\ty
                \twide = a\u3000b
                """);
        Files.createSymbolicLink(home.resolve(".gitconfig"), home.resolve("dotfiles/gitconfig"));
        writeFile(home, "dotfiles/header.cfg", "[flag]\n\theader = yes\n");
        writeFile(home, "dotfiles/beside-target.cfg", "[flag]\n\tbeside = yes\n");
        writeFile(home, "work.cfg", "[user]\n\tname = Work\n");
        for (String key : List.of("flag.header", "flag.beside", "user.name", "value.spaced", "value.wide"))
            assertEquals(gitConfigGet(repoDir, env, key), repo.config(key, env), key);
        // Git 2.43 folds literal tabs to spaces. Follow Git 2.53 and preserve the original character.
        assertEquals(Optional.of("x\ty"), repo.config("value.tabbed", env));
        assertEquals(Optional.of("Work"), repo.config("user.name", env));
        assertEquals(Optional.of("a  "), repo.config("value.spaced", env)); // the next line is a comment

        // A missing include in the deepest allowed file is skipped, not counted
        Path deep = tmp.resolve("deep-home");
        Map<String, String> deepEnv = Map.of("HOME", deep.toString());
        writeFile(deep, ".gitconfig", "[include]\n\tpath = f1.cfg\n");
        for (int i = 1; i < 10; i++) writeFile(deep, "f" + i + ".cfg", "[include]\n\tpath = f" + (i + 1) + ".cfg\n");
        writeFile(deep, "f10.cfg", "[include]\n\tpath = missing.cfg\n[depth]\n\tval = ok\n");
        assertEquals(gitConfigGet(repoDir, deepEnv, "depth.val"), repo.config("depth.val", deepEnv));

        // A value continued at EOF must not swallow the section addRemote appends
        Path config = repo.commonDir().resolve("config");
        Files.writeString(config, Files.readString(config) + "[user]\n\temail = work@example.org\\");
        repo.addRemote("origin", "https://example.org/r.git");
        assertEquals(gitConfigGet(repoDir, env, "user.email"), repo.config("user.email", env));
        assertEquals(gitConfigGet(repoDir, env, "remote.origin.url"), repo.config("remote.origin.url", env));

        // setKey replaces an entry on the header line together with its continuation line
        Files.writeString(config, Files.readString(config) + "[branch \"main\"] merge = refs/heads/old\\\nremote = bogus\n");
        GitConfig.setUpstream(Layout.open(repoDir), "main", "origin", "main");
        assertEquals("refs/heads/main\n", git(repoDir, env, "config", "--get-all", "branch.main.merge") + "\n");
        assertEquals(gitConfigGet(repoDir, env, "branch.main.remote"), Optional.of("origin"));
        Files.writeString(config, Files.readString(config) + "[branch \"dev\"] remote = first\n\tremote = previous\n");
        GitConfig.setUpstream(Layout.open(repoDir), "dev", "origin", "dev");
        assertEquals(gitConfigGet(repoDir, env, "branch.dev.remote"), Optional.of("origin")); // the last entry is replaced

        // A comment after a header is not a continued value, and renaming keeps an entry on the header line
        Files.writeString(config, Files.readString(config) + "[note] # x = \\\n[branch \"topic\"] merge = refs/heads/topic\n[user]\n\tname = After Comment\n");
        assertEquals(gitConfigGet(repoDir, env, "user.name"), repo.config("user.name", env));
        GitConfig.renameBranchSection(Layout.open(repoDir), "topic", "renamed");
        assertEquals(Optional.of("refs/heads/topic"), gitConfigGet(repoDir, env, "branch.renamed.merge"));

        // ~/ in gitdir: expands to the real home, so a symlinked HOME still matches repositories under the real one
        Path realHome = tmp.resolve("real-home");
        Path linkHome = Files.createSymbolicLink(tmp.resolve("link-home"), Files.createDirectories(realHome));
        Map<String, String> linkEnv = Map.of("HOME", linkHome.toString());
        Repository realRepo = Repository.init(realHome.resolve("work/r"));
        writeFile(realHome, ".gitconfig", "[includeIf \"gitdir:~/work/\"]\n\tpath = work.cfg\n");
        writeFile(realHome, "work.cfg", "[user]\n\tname = Real Work\n");
        assertEquals(gitConfigGet(realHome.resolve("work/r"), linkEnv, "user.name"), realRepo.config("user.name", linkEnv));
        assertEquals(Optional.of("Real Work"), realRepo.config("user.name", linkEnv));
    }

    @Test void configContinuationLinesAndWriterPreservation() throws Exception {
        Path home = tmp.resolve("cont-home");
        Map<String, String> env = Map.of("HOME", home.toString());
        Path repoDir = tmp.resolve("cont-repo");
        Repository repo = Repository.init(repoDir);

        writeFile(home, "extra.cfg", "[cont]\n\tfromInc = yes\n");
        writeFile(home, ".gitconfig", """
                [user]
                \tname = Sam \\
                Example
                \temail = sam@\\
                example.org
                [cont]
                \tspaces = foo\\
                  bar
                \tmulti = a\\
                b\\
                c
                \tquoted = "hello # \\
                ; world"
                \tescaped = C:\\\\foo\\\\
                \tafterEscaped = ok
                \ttriple = a\\\\\\
                b
                \tcommented = kept # trailing \\
                \tafterComment = also-ok
                \tbracket = foo\\
                [other]
                [include]
                \tpath = ex\\
                tra.cfg
                """);

        for (String key : List.of("user.name", "user.email", "cont.spaces", "cont.multi", "cont.quoted",
                "cont.escaped", "cont.afterEscaped", "cont.triple", "cont.commented", "cont.afterComment",
                "cont.bracket", "cont.fromInc")) {
            assertEquals(gitConfigGet(repoDir, env, key), repo.config(key, env), key);
        }
        Identity sam = repo.configuredIdentity(env).orElseThrow();
        assertEquals("Sam Example", sam.name());
        assertEquals("sam@example.org", sam.email());
        assertEquals(Optional.of("foo  bar"), repo.config("cont.spaces", env));
        assertEquals(Optional.of("hello # ; world"), repo.config("cont.quoted", env));
        assertEquals(Optional.of("C:\\foo\\"), repo.config("cont.escaped", env));
        assertEquals(Optional.of("a\\b"), repo.config("cont.triple", env));
        assertEquals(Optional.of("foo[other]"), repo.config("cont.bracket", env));
        assertEquals(Optional.of("yes"), repo.config("cont.fromInc", env));

        // Writers preserve untouched continuation lines byte-for-byte and cleanly replace continued keys they update
        Path localConfig = repo.commonDir().resolve("config");
        String continuedUser = "[user]\n\temail = kept@\\\nexample.org\n";
        String continuedBranch = """
                [branch "main"]
                \tdescription = line1 \\
                \tremote = not-a-key
                \tremote = old\\
                -remote
                \tmerge = refs/heads/\\
                old-branch
                """;
        Files.writeString(localConfig, Files.readString(localConfig) + continuedUser + continuedBranch);

        // addRemote keeps unrelated continued section byte-identical
        repo.addRemote("origin", "https://example.org/org/repo.git");
        String afterAddRemote = Files.readString(localConfig);
        assertTrue(afterAddRemote.contains(continuedUser), afterAddRemote);
        assertEquals(Optional.of("kept@example.org"), repo.config("user.email", Map.of()));

        // setUpstream replaces continued remote/merge without leaving orphaned lines, keeping description untouched
        GitConfig.setUpstream(Layout.open(repoDir), "main", "origin", "main");
        String afterUpstream = Files.readString(localConfig);
        assertTrue(afterUpstream.contains(continuedUser), afterUpstream);
        assertTrue(afterUpstream.contains("\tdescription = line1 \\\n\tremote = not-a-key\n"), afterUpstream);
        assertFalse(afterUpstream.contains("-remote"), afterUpstream);
        assertFalse(afterUpstream.contains("old-branch"), afterUpstream);
        assertEquals(Optional.of("origin"), gitConfigGet(repoDir, Map.of(), "branch.main.remote"));
        assertEquals(Optional.of("refs/heads/main"), gitConfigGet(repoDir, Map.of(), "branch.main.merge"));
        assertEquals(Optional.of("line1  remote = not-a-key"),
                gitConfigGet(repoDir, Map.of(), "branch.main.description").map(s -> s.replace('\t', ' ')));
        assertEquals(Optional.of("origin"), repo.config("branch.main.remote", Map.of()));
        assertEquals(Optional.of("refs/heads/main"), repo.config("branch.main.merge", Map.of()));
        assertEquals(Optional.of("line1 \tremote = not-a-key"), repo.config("branch.main.description", Map.of()));
    }

    @Test void openRepositoryHonorsLocalConfigIncludesAndIncludeIf() throws Exception {
        // Normal worktree repository created with real git whose .git/config includes another file
        Path normal = Files.createDirectories(tmp.resolve("open-normal"));
        git(normal, "init", "-b", "main");
        writeFile(tmp, "shared.gitconfig", "[custom]\n\tfromShared = yes\n");
        Path normalConfig = normal.resolve(".git/config");
        String baseNormalConfig = Files.readString(normalConfig);
        Files.writeString(normalConfig, baseNormalConfig + "[include]\n\tpath = ../../shared.gitconfig\n");
        Repository opened = Repository.open(normal);
        assertFalse(opened.isBare());
        assertEquals(Optional.of("yes"), opened.config("custom.fromShared", Map.of()));

        // Included core.worktree makes open fail with the existing message
        writeFile(normal.resolve(".git"), "wt.cfg", "[core]\n\tworktree = ../other\n");
        Files.writeString(normalConfig, baseNormalConfig + "[include]\n\tpath = wt.cfg\n");
        IOException wtErr = assertThrows(IOException.class, () -> Repository.open(normal));
        assertEquals("Unsupported repository format or custom core.worktree", wtErr.getMessage());

        // Included core.repositoryformatversion = 1 makes open fail (and include position is honored)
        writeFile(normal.resolve(".git"), "fmt1.cfg", "[core]\n\trepositoryformatversion = 1\n");
        Files.writeString(normalConfig, baseNormalConfig + "[include]\n\tpath = fmt1.cfg\n");
        IOException fmtErr = assertThrows(IOException.class, () -> Repository.open(normal));
        assertEquals("Unsupported repository format or custom core.worktree", fmtErr.getMessage());
        Files.writeString(normalConfig, "[include]\n\tpath = fmt1.cfg\n" + baseNormalConfig);
        assertFalse(Repository.open(normal).isBare()); // later inline repositoryformatversion = 0 wins

        // Conditional includeIf (gitdir, gitdir/i, onbranch) is evaluated against admin/HEAD during open
        Files.writeString(normalConfig, baseNormalConfig
                + "[includeIf \"gitdir:nonexistent/\"]\n\tpath = wt.cfg\n"
                + "[includeIf \"onbranch:other\"]\n\tpath = fmt1.cfg\n");
        assertFalse(Repository.open(normal).isBare());

        Files.writeString(normalConfig, baseNormalConfig + "[includeIf \"gitdir/i:OPEN-NORMAL/\"]\n\tpath = wt.cfg\n");
        assertEquals("Unsupported repository format or custom core.worktree",
                assertThrows(IOException.class, () -> Repository.open(normal)).getMessage());

        Files.writeString(normalConfig, baseNormalConfig + "[includeIf \"onbranch:main\"]\n\tpath = fmt1.cfg\n");
        assertEquals("Unsupported repository format or custom core.worktree",
                assertThrows(IOException.class, () -> Repository.open(normal)).getMessage());

        // Included core.bare = true is honored when opening a git dir (same as inline bare)
        Path bareGit = Files.createDirectories(tmp.resolve("open-bare.git"));
        git(bareGit, "init", "--bare", "-b", "main");
        Path bareConfig = bareGit.resolve("config");
        writeFile(bareGit, "bare-true.cfg", "[core]\n\tbare = tr\\\nue\n");
        Files.writeString(bareConfig, "[core]\n\trepositoryformatversion = 0\n[include]\n\tpath = bare-tr\\\nue.cfg\n");
        Repository bareRepo = Repository.open(bareGit);
        assertTrue(bareRepo.isBare());
        assertTrue(Layout.open(bareGit).isBareCommon());

        // Valueless bare in an include means true; empty value means false; invalid value throws "Invalid core.bare"
        writeFile(bareGit, "bare-valueless.cfg", "[core]\n\tbare\n");
        Files.writeString(bareConfig, "[core]\n\trepositoryformatversion = 0\n\tbare = false\n[include]\n\tpath = bare-valueless.cfg\n");
        assertTrue(Repository.open(bareGit).isBare());

        writeFile(bareGit, "bare-empty.cfg", "[core]\n\tbare =\n");
        Files.writeString(bareConfig, "[core]\n\trepositoryformatversion = 0\n\tbare = true\n[include]\n\tpath = bare-empty.cfg\n");
        assertEquals("Open the worktree root, not its metadata directory",
                assertThrows(IOException.class, () -> Repository.open(bareGit)).getMessage());

        writeFile(bareGit, "bare-bad.cfg", "[core]\n\tbare = maybe\n");
        Files.writeString(bareConfig, "[core]\n\trepositoryformatversion = 0\n[include]\n\tpath = bare-bad.cfg\n");
        assertEquals("Invalid core.bare",
                assertThrows(IOException.class, () -> Repository.open(bareGit)).getMessage());

        // Include cycle in repository config fails open with depth limit error
        Files.writeString(normalConfig, baseNormalConfig + "[include]\n\tpath = config\n");
        IOException cycleErr = assertThrows(IOException.class, () -> Repository.open(normal));
        assertTrue(cycleErr.getMessage().toLowerCase(Locale.ROOT).contains("depth"), cycleErr.getMessage());

        // config.worktree does not affect open's repository format / core.worktree check
        Files.writeString(normalConfig, baseNormalConfig + "[extensions]\n\tworktreeConfig = true\n");
        writeFile(normal.resolve(".git"), "config.worktree", "[core]\n\tworktree = ../ignored\n\trepositoryformatversion = 1\n");
        assertFalse(Repository.open(normal).isBare());

        // An include setting version 0 cannot hide Git's inline version 1
        writeFile(normal.resolve(".git"), "fmt0.cfg", "[core]\n\trepositoryformatversion = 0\n");
        Files.writeString(normalConfig, baseNormalConfig.replace("repositoryformatversion = 0", "repositoryformatversion = 1")
                + "[include]\n\tpath = fmt0.cfg\n");
        assertThrows(IOException.class, () -> Repository.open(normal));

        // A UTF-8 BOM before the first section of an included file does not hide its keys
        Files.writeString(normal.resolve(".git/bom.cfg"), "\uFEFF[core]\n\tworktree = ../other\n");
        Files.writeString(normalConfig, baseNormalConfig + "[include]\n\tpath = bom.cfg\n");
        assertThrows(IOException.class, () -> Repository.open(normal));

        // A linked worktree's onbranch: include cannot make the common repository look bare
        Files.writeString(normalConfig, baseNormalConfig);
        git(normal, "commit", "--allow-empty", "-q", "-m", "c");
        git(normal, "worktree", "add", "-q", "-b", "topic", "../open-topic");
        writeFile(normal.resolve(".git"), "bare.cfg", "[core]\n\tbare = true\n");
        Files.writeString(normalConfig, baseNormalConfig + "[includeIf \"onbranch:topic\"]\n\tpath = bare.cfg\n");
        assertFalse(Layout.open(tmp.resolve("open-topic")).isBareCommon());
    }
}
