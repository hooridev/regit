package dev.hoori.regit;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Operation-local directory scopes. An excluded parent closes its entire subtree. */
final class IgnoreRules {
    private record Rule(IgnoreGlob glob, boolean anchored, boolean directoryOnly, boolean exclude) {}
    private record Scope(Path directory, Scope parent, List<Rule> rules, boolean excluded) {
        boolean excludes(Path path, boolean directory) {
            if (excluded) return true;
            String name = path.getFileName().toString();
            for (Scope scope = this; scope != null; scope = scope.parent) {
                String relative = null;
                for (Rule rule : scope.rules.reversed()) {
                    if (rule.directoryOnly && !directory) continue;
                    if (rule.anchored && relative == null)
                        relative = scope.directory.relativize(path).toString().replace(File.separatorChar, '/');
                    if (rule.glob.matches(rule.anchored ? relative : name)) return rule.exclude;
                }
            }
            return false;
        }
    }

    private final Map<Path,Scope> scopes = new HashMap<>();
    IgnoreRules(Layout layout) throws IOException {
        this(layout, System.getenv());
    }

    IgnoreRules(Layout layout, Map<String, String> env) throws IOException {
        Path root = layout.root();
        var rules = new ArrayList<Rule>();
        Path global = globalExcludes(layout, env);
        if (global != null) {
            try { read(global, rules); } catch (AccessDeniedException unreadable) {} // Git warns and goes on
        }
        read(layout.common().resolve("info/exclude"), rules, NOFOLLOW_LINKS);
        read(root.resolve(".gitignore"), rules, NOFOLLOW_LINKS);
        scopes.put(root, new Scope(root, null, rules, false));
    }

    private static Path globalExcludes(Layout layout, Map<String, String> env) throws IOException {
        Optional<String> configured = GitConfig.get(layout, "core.excludesFile", env);
        if (configured.isPresent()) {
            return GitConfig.expandPath(layout.root(), configured.get(), env.get("HOME"));
        }
        String xdg = env.get("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isEmpty()) return Path.of(xdg, "git", "ignore");
        String home = env.get("HOME");
        return home != null && !home.isEmpty() ? Path.of(home, ".config", "git", "ignore") : null;
    }

    boolean excludes(Path path, boolean directory) throws IOException {
        return scope(path.getParent()).excludes(path, directory);
    }

    private Scope scope(Path dir) throws IOException {
        var existing = scopes.get(dir);
        if (existing != null) return existing;
        var parent = scope(dir.getParent());
        boolean excluded = parent.excludes(dir, true);
        var rules = new ArrayList<Rule>();
        if (!excluded) read(dir.resolve(".gitignore"), rules, NOFOLLOW_LINKS);
        var result = !excluded && rules.isEmpty() ? parent : new Scope(dir, parent, rules, excluded);
        scopes.put(dir, result);
        return result;
    }

    private static void read(Path file, List<Rule> rules, LinkOption... options) throws IOException {
        byte[] bytes;
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class, options).isRegularFile()) return;
            try (var input = Files.newInputStream(file, options)) { bytes = input.readAllBytes(); }
        } catch (NoSuchFileException absent) { return; } // No rules at this level.
        // Like Git: skip a UTF-8 BOM, split on LF, drop a CR before it, and skip comments before decoding.
        int start = bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF && (bytes[1] & 0xff) == 0xBB && (bytes[2] & 0xff) == 0xBF ? 3 : 0;
        var utf8 = StandardCharsets.UTF_8.newDecoder();
        for (int i = start; i <= bytes.length; i++) {
            if (i < bytes.length && bytes[i] != '\n') continue;
            int end = i > start && bytes[i - 1] == '\r' ? i - 1 : i;
            if (end > start && bytes[start] != '#') add(utf8.decode(ByteBuffer.wrap(bytes, start, end - start)).toString(), rules);
            start = i + 1;
        }
    }

    private static void add(String line, List<Rule> rules) {
        if (line.startsWith("#")) return;
        int end = line.length();
        while (end > 0 && line.charAt(end - 1) == ' ') {
            int escape = end - 1;
            while (escape > 0 && line.charAt(escape - 1) == '\\') escape--;
            if (((end - 1 - escape) & 1) != 0) break;
            end--;
        }
        boolean exclude = !line.startsWith("!");
        int start = exclude ? 0 : 1;
        boolean directory = end > start && line.charAt(end - 1) == '/';
        if (directory) end--;
        if (start >= end) return;
        String pattern = line.substring(start, end);
        boolean anchored = pattern.indexOf('/') >= 0;
        if (pattern.startsWith("/")) pattern = pattern.substring(1);
        rules.add(new Rule(new IgnoreGlob(pattern), anchored, directory, exclude));
    }
}
