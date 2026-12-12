package dev.hoori.regit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.InteropTest.*;
import static org.junit.jupiter.api.Assertions.*;

class BlameTest {
    @TempDir Path root;
    Repository repo;

    @BeforeEach void init() throws IOException { repo = Repository.init(root).withAuthor(WHO); }

    private Commit commit(String path, String content, String author) throws IOException {
        Files.writeString(root.resolve(path), content);
        repo.stageAll();
        return repo.commit("by " + author + "\n", new Identity(author, author + "@example.org", WHO.when()), WHO);
    }

    private void compare(String path, String revision, List<BlameLine> lines) throws Exception {
        String nativeBlame = git(root, "blame", "--line-porcelain", revision, "--", path);
        var headers = nativeBlame.lines().filter(line -> line.matches("[0-9a-f]{40} [0-9]+ [0-9]+( [0-9]+)?")).toList();
        var paths = nativeBlame.lines().filter(line -> line.startsWith("filename ")).toList();
        assertEquals(headers.size(), lines.size());
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            String[] fields = headers.get(i).split(" ");
            assertEquals(fields[0], line.commit().id());
            assertEquals(Integer.parseInt(fields[1]), line.originalLine());
            assertEquals(Integer.parseInt(fields[2]), line.lineNumber());
            assertEquals("filename " + line.originalPath(), paths.get(i));
        }
        assertEquals(repo.showText(CommitRef.of(revision), path),
                String.join("", lines.stream().map(BlameLine::content).toList()));
    }

    @Test void tracksInsertionsDeletionsExactRenamesAndCommittedText() throws Exception {
        var original = commit("before", "one\ntwo\nthree\nfour\nfive\n", "Amy");
        commit("before", "zero\none\nthree\nfour\nfive\n", "Bo");
        Files.move(root.resolve("before"), root.resolve("after"));
        repo.stageAll();
        repo.commit("rename\n");
        commit("after", "zero\none\nthree\nFOUR\nfive\nlast", "Cam");
        git(root, "gc", "--prune=now");
        Files.writeString(root.resolve("after"), "not committed\n");
        repo.stage("after");
        Files.writeString(root.resolve("after"), "not staged\n");
        var lines = repo.blame(root.resolve("after"));
        compare("after", "HEAD", lines);
        assertEquals(List.of("Bo", "Amy", "Amy", "Cam", "Amy", "Cam"),
                lines.stream().map(l -> l.author().name()).toList());
        assertEquals("last", lines.getLast().content());
        compare("before", original.id(), repo.blame(original, "before"));
    }

    @Test void assignsLinesToBothMergeParentsAndDistinguishesCopies() throws Exception {
        String base = "start\na\nb\nc\nd\ne\nend\n";
        commit("note", base, "Amy");
        var branch = repo.checkoutNewBranch("feature");
        commit("note", base.replace("end", "feature"), "Bo");
        repo.switchBranch("main");
        commit("note", base.replace("start", "main"), "Cam");
        repo.merge(branch);
        compare("note", "HEAD", repo.blame("note"));
        assertEquals("Bo", repo.blame("note").getLast().author().name());
        Files.copy(root.resolve("note"), root.resolve("copy"));
        repo.stage("copy");
        Commit copy = repo.commit("copy\n");
        assertTrue(repo.blame("copy").stream().allMatch(line -> line.commit().equals(copy)));
    }

    @Test void onlyFollowsOneToOneRenamesAcrossDirectories() throws Exception {
        Commit source = commit("source", "text\n", "Amy");
        Files.createDirectory(root.resolve("dir"));
        Files.move(root.resolve("source"), root.resolve("dir/target"));
        repo.stageAll();
        repo.commit("move into directory\n");
        assertEquals(source, repo.blame("dir/target").getFirst().commit());

        Files.move(root.resolve("dir/target"), root.resolve("first"));
        Files.copy(root.resolve("first"), root.resolve("second"));
        repo.stageAll();
        Commit split = repo.commit("replace one file with two identical files\n");
        assertEquals(split, repo.blame("first").getFirst().commit());
        assertEquals(split, repo.blame("second").getFirst().commit());
        Files.delete(root.resolve("second"));
        Files.move(root.resolve("first"), root.resolve("third"));
        repo.stageAll();
        Commit combined = repo.commit("collapse duplicates\n");
        assertEquals(combined, repo.blame("third").getFirst().commit());
    }

    @Test void followsAnEditedMoveAndAttributesTheNewPackageLine() throws Exception {
        String old = "package old;\n\nclass Parser {\n    int parse() { return 1; }\n}\n";
        Files.createDirectory(root.resolve("old"));
        commit("old/Parser.java", old, "Amy");
        commit("old/Other.java", "unrelated\n", "Bo");
        Files.createDirectory(root.resolve("next"));
        Files.delete(root.resolve("old/Parser.java"));
        Files.move(root.resolve("old/Other.java"), root.resolve("next/Other.java"));
        commit("next/Parser.java", old.replace("package old", "package next"), "Cam");
        var lines = repo.blame("next/Parser.java");
        compare("next/Parser.java", "HEAD", lines);
        assertEquals("Cam", lines.getFirst().author().name());
        assertEquals("Amy", lines.getLast().author().name());
        assertEquals("old/Parser.java", lines.getLast().originalPath());
    }

    @Test void attributesRepeatedSeparatorsAroundInsertedBlocks() throws Exception {
        commit("sections", "a\n\nb\n\nc\n", "Amy");
        commit("sections", "A\n\nnew\n\nb\n\nC\n", "Bo");
        compare("sections", "HEAD", repo.blame("sections"));
        commit("sections", "A\n\nnew\n\ninserted\n\nb\n\nC\n", "Cam");
        compare("sections", "HEAD", repo.blame("sections"));
    }

    @Test void keepsAnIntactBodyTogetherWhenAnEditedCopyIsInserted() throws Exception {
        String body = "first\nsecond\nthird\nfourth\n";
        var original = commit("sections", "header\n" + body + "end\n", "Amy");
        var edited = commit("sections", "renamed\n" + body + "copy\nfirst\nsecond\nextra\nthird\nfourth\nmore\nend\n", "Bo");
        var lines = repo.blame("sections");
        compare("sections", "HEAD", lines);
        assertEquals(original, lines.get(1).commit());
        assertEquals(edited, lines.get(6).commit());
    }

    @Test void emptyMissingBinaryAndForeignBranch() throws Exception {
        commit("empty", "", "Amy");
        assertEquals(List.of(), repo.blame("empty"));
        assertThrows(IOException.class, () -> repo.blame("missing"));
        assertThrows(IOException.class, () -> repo.blame("../outside"));
        Files.write(root.resolve("binary"), new byte[]{1, 0, 3});
        repo.stage("binary");
        repo.commit("binary\n");
        assertThrows(IOException.class, () -> repo.blame("binary"));
        var other = Repository.init(root.resolve("other"));
        assertThrows(IOException.class, () -> repo.blame(other.currentBranch(), "empty"));
    }
}
