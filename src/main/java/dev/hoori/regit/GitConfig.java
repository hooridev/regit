package dev.hoori.regit;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.hoori.regit.GitFiles.Lock;

/** Minimal Git-compatible reader and atomic writer for Git {@code config} files. */
final class GitConfig {
    record Section(String type, String subsection, List<String> lines) {
        boolean matches(String expectedType, String expectedSub) {
            return type.equalsIgnoreCase(expectedType) && Objects.equals(subsection, expectedSub);
        }
    }

    record Upstream(String remote, String branch) {}

    private static final int MAX_INCLUDE_DEPTH = 10;

    private GitConfig() {}

    static Optional<String> get(Layout layout, String key, Map<String, String> env) throws IOException {
        return get(layout, key, env, "");
    }

    static boolean logAllRefUpdates(Layout layout) throws IOException {
        var value = get(layout, "core.logAllRefUpdates", System.getenv(), "true");
        if (value.isEmpty()) return layout.root() != null;
        return switch (value.get().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "on", "1", "always" -> true;
            case "false", "no", "off", "0", "" -> false;
            default -> throw new IOException("Invalid core.logAllRefUpdates");
        };
    }

    static Optional<Identity> identity(Layout layout, Map<String, String> env) throws IOException {
        Optional<String> name = get(layout, "user.name", env).filter(v -> !v.isBlank());
        if (name.isEmpty()) return Optional.empty();
        Optional<String> email = get(layout, "user.email", env).filter(v -> !v.isBlank());
        return email.map(address -> Identity.now(name.get(), address));
    }

    private static Optional<String> get(Layout layout, String key, Map<String, String> env, String valueless)
            throws IOException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(env, "env");
        int firstDot = key.indexOf('.');
        int lastDot = key.lastIndexOf('.');
        if (firstDot <= 0 || lastDot == key.length() - 1) {
            throw new IllegalArgumentException("Invalid config key: " + key);
        }
        String section = key.substring(0, firstDot);
        String subsection = firstDot == lastDot ? null : key.substring(firstDot + 1, lastDot);
        String name = key.substring(lastDot + 1);

        var ctx = new IncludeContext(layout, env.get("HOME"));
        Optional<String> found = null;
        for (Path global : globalFiles(env)) {
            if (Files.exists(global) && !Files.isReadable(global)) continue; // Git skips an unreadable user config
            Optional<String> v = lookupFile(global, section, subsection, name, ctx, 0);
            if (v != null) found = v;
        }
        Path commonConfig = layout.common().resolve("config");
        List<Section> common = parse(commonConfig, true);
        Optional<String> localValue = lookupSections(commonConfig, common, section, subsection, name, ctx, 0);
        if (localValue != null) found = localValue;
        Optional<String> worktreeConfig = lookupDirect(common, "extensions", null, "worktreeConfig");
        if (worktreeConfig != null && isTrue(worktreeConfig.orElse("true"))) {
            Optional<String> worktreeValue = lookupFile(
                    layout.admin().resolve("config.worktree"), section, subsection, name, ctx, 0);
            if (worktreeValue != null) found = worktreeValue;
        }
        return found == null ? Optional.empty() : Optional.of(found.orElse(valueless));
    }

    /** Read a key from {@code <common>/config} only, following includes; a valueless entry returns {@code "true"}. */
    static Optional<String> getLocal(Layout layout, String section, String key, Map<String, String> env) throws IOException {
        var ctx = new IncludeContext(layout, env.get("HOME"));
        Optional<String> found = lookupFile(layout.common().resolve("config"), section, null, key, ctx, 0);
        return found == null ? Optional.empty() : Optional.of(found.orElse("true"));
    }

    /** Like {@link #getLocal} without following includes, as Git's repository format check reads it. */
    static Optional<String> getDirect(Layout layout, String section, String key) throws IOException {
        // Strict: open fails on a repository config the writers could not parse, before any operation starts.
        Optional<String> found = lookupDirect(parse(layout.common().resolve("config")), section, null, key);
        return found == null ? Optional.empty() : Optional.of(found.orElse("true"));
    }

    private static List<Path> globalFiles(Map<String, String> env) {
        String home = env.get("HOME");
        String xdg = env.get("XDG_CONFIG_HOME");
        var files = new ArrayList<Path>(2);
        if (xdg != null && !xdg.isEmpty()) {
            files.add(Path.of(xdg, "git", "config"));
        } else if (home != null && !home.isEmpty()) {
            files.add(Path.of(home, ".config", "git", "config"));
        }
        if (home != null && !home.isEmpty()) {
            files.add(Path.of(home, ".gitconfig"));
        }
        return files;
    }

    private static Optional<String> lookupDirect(List<Section> sections, String type, String subsection, String key) {
        Optional<String> found = null;
        for (Section s : sections) {
            if (s.matches(type, subsection)) {
                Optional<String> v = entry(s, key);
                if (v != null) found = v;
            }
        }
        return found;
    }

    private static Optional<String> lookupFile(Path file, String type, String subsection, String key,
                                               IncludeContext ctx, int depth) throws IOException {
        return lookupSections(file, parse(file, true), type, subsection, key, ctx, depth);
    }

    private static Optional<String> lookupSections(Path file, List<Section> sections, String type, String subsection,
                                                   String key, IncludeContext ctx, int depth) throws IOException {
        Optional<String> found = null;
        for (Section s : sections) {
            if (s.matches(type, subsection)) {
                Optional<String> v = entry(s, key);
                if (v != null) found = v;
            }
            if (isActiveInclude(s, file, ctx)) {
                for (Optional<String> rawPath : entries(s, "path")) {
                    Path target = rawPath.isEmpty() ? null : expandPath(file.toAbsolutePath().getParent(), rawPath.get(), ctx.home);
                    if (target == null || !Files.exists(target)) continue; // Git skips a missing file before counting depth
                    if (depth >= MAX_INCLUDE_DEPTH) {
                        throw new IOException("Exceeded maximum include depth (" + MAX_INCLUDE_DEPTH + ") while including " + target);
                    }
                    Optional<String> v = lookupFile(target, type, subsection, key, ctx, depth + 1);
                    if (v != null) found = v;
                }
            }
        }
        return found;
    }

    private static final class IncludeContext {
        final Layout layout;
        final String home;
        private List<String> gitDirs;
        private Optional<String> branch;

        IncludeContext(Layout layout, String home) {
            this.layout = layout;
            this.home = home;
        }

        List<String> gitDirs() {
            if (gitDirs == null) {
                var dirs = new ArrayList<String>(2);
                String admin = stripTrailingSlash(toSlash(layout.admin().toAbsolutePath().normalize().toString()));
                dirs.add(admin);
                try {
                    String real = stripTrailingSlash(toSlash(layout.admin().toRealPath().toString()));
                    if (!real.equals(admin)) dirs.add(real);
                } catch (IOException ignored) {}
                gitDirs = dirs;
            }
            return gitDirs;
        }

        Optional<String> branch() throws IOException {
            if (branch == null) {
                branch = Files.isRegularFile(layout.head()) ? layout.currentBranchOptional() : Optional.empty();
            }
            return branch;
        }
    }

    private static boolean isActiveInclude(Section section, Path includingFile, IncludeContext ctx) throws IOException {
        if (section.type().equalsIgnoreCase("include")) return section.subsection() == null;
        if (!section.type().equalsIgnoreCase("includeIf") || section.subsection() == null) return false;
        String cond = section.subsection();
        if (cond.startsWith("gitdir:")) return matchesGitdir(cond.substring(7), false, includingFile, ctx);
        if (cond.startsWith("gitdir/i:")) return matchesGitdir(cond.substring(9), true, includingFile, ctx);
        if (cond.startsWith("onbranch:")) return matchesOnbranch(cond.substring(9), ctx);
        return false;
    }

    /** Git's include_by_gitdir: {@code ./} is the real directory of the including file, compared literally. */
    private static boolean matchesGitdir(String pattern, boolean ignoreCase, Path includingFile, IncludeContext ctx) {
        if (pattern.isEmpty()) return false;
        int prefix = 0;
        if (pattern.startsWith("~/")) {
            if (ctx.home == null || ctx.home.isEmpty()) return false;
            String home;
            try { home = toSlash(Path.of(ctx.home).toRealPath().toString()); } // Git expands ~ to the real home here
            catch (IOException e) { home = toSlash(ctx.home); }
            home = stripTrailingSlash(home);
            pattern = (home.equals("/") ? "" : home) + pattern.substring(1);
        } else if (pattern.startsWith("./")) {
            String dir;
            try { dir = toSlash(includingFile.toRealPath().getParent().toString()); }
            catch (IOException e) { return false; }
            if (!dir.endsWith("/")) dir += "/";
            prefix = dir.length();
            pattern = dir + pattern.substring(2);
        } else if (!pattern.startsWith("/") && !(pattern.length() >= 2 && pattern.charAt(1) == ':')) {
            pattern = "**/" + pattern;
        }
        if (pattern.endsWith("/")) pattern += "**";
        String literal = pattern.substring(0, prefix);
        for (String text : ctx.gitDirs()) {
            if (text.length() < prefix) continue;
            String head = text.substring(0, prefix);
            if (!(ignoreCase ? asciiLower(head).equals(asciiLower(literal)) : head.equals(literal))) continue;
            if (globMatches(pattern.substring(prefix), text.substring(prefix), ignoreCase)) return true;
        }
        return false;
    }

    private static boolean matchesOnbranch(String rawPattern, IncludeContext ctx) throws IOException {
        Optional<String> branch = ctx.branch();
        if (branch.isEmpty()) return false;
        String glob = rawPattern.endsWith("/") ? rawPattern + "**" : rawPattern;
        return globMatches(glob, branch.get(), false);
    }

    private static boolean globMatches(String pattern, String text, boolean ignoreCase) {
        // shortcut: folds ASCII letters only, like Git; [[:upper:]] under gitdir/i: still matches upper case only.
        if (ignoreCase) { pattern = asciiLower(pattern); text = asciiLower(text); }
        return new IgnoreGlob(pattern).matches(text);
    }

    private static String asciiLower(String s) {
        var out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return out.toString();
    }

    /** Expand a Git config path ({@code ~/} against {@code home}, relative paths against {@code baseDir}); null if unusable. */
    static Path expandPath(Path baseDir, String rawPath, String home) {
        if (rawPath.isEmpty() || rawPath.equals("~")) return null;
        if (rawPath.startsWith("~/")) {
            if (home == null || home.isEmpty()) return null;
            String base = stripTrailingSlash(home);
            return Path.of(base.equals("/") ? rawPath.substring(1) : base + rawPath.substring(1));
        }
        Path target = Path.of(rawPath);
        if (target.isAbsolute()) return target;
        return baseDir == null ? target : baseDir.resolve(target);
    }

    private static String toSlash(String path) {
        return path.replace('\\', '/');
    }

    private static String stripTrailingSlash(String path) {
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        return path.substring(0, end);
    }

    private static boolean isTrue(String value) {
        if (value == null) return false;
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "yes", "on", "1" -> true;
            default -> false;
        };
    }

    static Map<String, String> remotes(Layout layout) throws IOException {
        var result = new TreeMap<String, String>();
        for (Section s : parse(layout.common().resolve("config"))) {
            if (s.type().equalsIgnoreCase("remote") && s.subsection() != null) {
                String url = value(s, "url");
                if (url != null) result.put(s.subsection(), url);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    static Optional<String> remoteUrl(Layout layout, String name) throws IOException {
        return Optional.ofNullable(remotes(layout).get(name));
    }

    static void addRemote(Layout layout, String name, String url) throws IOException {
        validateRemoteName(name);
        Objects.requireNonNull(url, "url");
        if (url.isBlank()) throw new IOException("Remote URL must not be blank");
        if (url.startsWith("http://") || url.startsWith("https://")) SmartHttpRemote.parse(url);
        else if (SshRemote.matches(url)) SshRemote.parse(url);
        Path file = layout.common().resolve("config");
        try (var lock = new Lock(file)) {
            List<Section> sections = parse(file);
            for (Section s : sections) {
                if (s.matches("remote", name)) throw new IOException("Remote already exists: " + name);
            }
            var lines = new ArrayList<String>();
            lines.add("[remote \"" + escape(name) + "\"]");
            lines.add("\turl = " + encode(url));
            lines.add("\tfetch = +refs/heads/*:refs/remotes/" + name + "/*");
            sections.add(new Section("remote", name, lines));
            lock.publish(serialize(sections));
        }
    }

    static void removeRemote(Layout layout, String name) throws IOException {
        Path file = layout.common().resolve("config");
        try (var lock = new Lock(file)) {
            List<Section> sections = parse(file);
            boolean removed = sections.removeIf(s -> s.matches("remote", name));
            if (!removed) throw new IOException("No such remote: " + name);
            lock.publish(serialize(sections));
        }
    }

    static Optional<Upstream> upstream(Layout layout, String branchName) throws IOException {
        String remote = null;
        String merge = null;
        for (Section s : parse(layout.common().resolve("config"))) {
            if (s.matches("branch", branchName)) {
                String r = value(s, "remote");
                String m = value(s, "merge");
                if (r != null) remote = r;
                if (m != null) merge = m;
            }
        }
        if (remote == null || merge == null) return Optional.empty();
        String target = merge.startsWith("refs/heads/") ? merge.substring(11) : merge;
        return Optional.of(new Upstream(remote, target));
    }

    static void setUpstream(Layout layout, String branchName, String remoteName, String remoteBranch) throws IOException {
        Path file = layout.common().resolve("config");
        try (var lock = new Lock(file)) {
            List<Section> sections = parse(file);
            Section existing = null;
            for (Section s : sections) {
                if (s.matches("branch", branchName)) { existing = s; break; }
            }
            if (existing == null) {
                var lines = new ArrayList<String>();
                lines.add("[branch \"" + escape(branchName) + "\"]");
                lines.add("\tremote = " + remoteName);
                lines.add("\tmerge = refs/heads/" + remoteBranch);
                sections.add(new Section("branch", branchName, lines));
            } else {
                setKey(existing.lines(), "remote", remoteName);
                setKey(existing.lines(), "merge", "refs/heads/" + remoteBranch);
            }
            lock.publish(serialize(sections));
        }
    }

    static void renameBranchSection(Layout layout, String oldName, String newName) throws IOException {
        Path file = layout.common().resolve("config");
        try (var lock = new Lock(file)) {
            List<Section> sections = parse(file);
            boolean changed = false;
            for (int i = 0; i < sections.size(); i++) {
                Section s = sections.get(i);
                if (s.matches("branch", oldName)) {
                    var updatedLines = new ArrayList<>(s.lines());
                    String raw = updatedLines.get(0), header = raw.strip(); // keep an entry after the header verbatim
                    String suffix = raw.substring(raw.indexOf(header) + headerEnd(header) + 1);
                    updatedLines.set(0, "[branch \"" + escape(newName) + "\"]" + suffix);
                    sections.set(i, new Section("branch", newName, updatedLines));
                    changed = true;
                }
            }
            if (changed) lock.publish(serialize(sections));
        }
    }

    static void removeBranchSection(Layout layout, String branchName) throws IOException {
        Path file = layout.common().resolve("config");
        try (var lock = new Lock(file)) {
            List<Section> sections = parse(file);
            if (sections.removeIf(s -> s.matches("branch", branchName))) {
                lock.publish(serialize(sections));
            }
        }
    }

    private static void validateRemoteName(String name) throws IOException {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty() || name.contains("/") || name.contains("..") || name.startsWith("-")
                || name.chars().anyMatch(c -> c <= 32 || c == 127 || "~^:?*[\\\"".indexOf(c) >= 0)) {
            throw new IOException("Invalid remote name: " + name);
        }
    }

    private static List<Section> parse(Path file) throws IOException { return parse(file, false); }

    /**
     * {@code lenient} is for read-only lookups: bytes that are not UTF-8 (a Latin-1 comment or name) become U+FFFD
     * instead of failing, as Git reads bytes. Writers parse strictly so they never write such a file back altered.
     */
    private static List<Section> parse(Path file, boolean lenient) throws IOException {
        var sections = new ArrayList<Section>();
        if (!Files.exists(file)) return sections;
        Section current = null;
        int cont = -1;
        for (String raw : lenient ? new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8).lines().toList()
                : Files.readAllLines(file)) {
            if (current == null && raw.startsWith("\uFEFF")) raw = raw.substring(1); // Git skips a UTF-8 BOM
            if (cont >= 0) {
                current.lines().add(raw);
                cont = continuationState(raw, cont == 1);
                continue;
            }
            String stripped = raw.strip();
            if (stripped.startsWith("[")) {
                int end = headerEnd(stripped);
                if (end < 0) throw new IOException("Invalid Git config section: " + raw);
                String header = stripped.substring(1, end).strip();
                String type;
                String sub = null;
                int quote = header.indexOf('"');
                if (quote >= 0) {
                    type = header.substring(0, quote).strip();
                    int lastQuote = header.lastIndexOf('"');
                    if (lastQuote <= quote) throw new IOException("Invalid Git config subsection: " + raw);
                    sub = unescape(header.substring(quote + 1, lastQuote));
                } else {
                    type = header;
                }
                var lines = new ArrayList<String>();
                lines.add(raw);
                current = new Section(type, sub, lines);
                sections.add(current);
                String rest = stripped.substring(end + 1).strip();
                int eq = rest.startsWith("#") || rest.startsWith(";") ? -1 : rest.indexOf('=');
                if (eq >= 0) cont = continuationState(rest.substring(eq + 1), false);
            } else {
                if (current == null) {
                    var lines = new ArrayList<String>();
                    lines.add(raw);
                    current = new Section("", null, lines);
                    sections.add(current);
                } else {
                    current.lines().add(raw);
                }
                if (!stripped.isEmpty() && !stripped.startsWith("#") && !stripped.startsWith(";")) {
                    int eq = raw.indexOf('=');
                    if (eq >= 0) cont = continuationState(raw.substring(eq + 1), false);
                }
            }
        }
        if (cont >= 0) current.lines().add(""); // end the value continued at EOF, so appended lines stay separate
        return sections;
    }

    /** Index of the {@code ]} closing a section header, honoring quotes; -1 when missing. */
    private static int headerEnd(String stripped) {
        boolean quoted = false;
        for (int i = 1; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            if (quoted && c == '\\') i++;
            else if (c == '"') quoted = !quoted;
            else if (!quoted && c == ']') return i;
        }
        return -1;
    }

    private static String value(Section section, String key) {
        Optional<String> found = entry(section, key);
        return found == null ? null : found.orElse("true");
    }

    /** Last entry for {@code key}: null when absent, empty for a valueless entry (Git's implicit boolean true). */
    private static Optional<String> entry(Section section, String key) {
        var all = entries(section, key);
        return all.isEmpty() ? null : all.getLast();
    }

    /** Every entry for {@code key} in file order, continuation lines joined; empty for a valueless entry. */
    private static List<Optional<String>> entries(Section section, String key) {
        var values = new ArrayList<Optional<String>>();
        List<String> lines = section.lines();
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (i == 0) { // Git also reads an entry on the header line: [include] path = x
                if (section.type().isEmpty()) continue;
                String header = raw.strip();
                raw = header.substring(headerEnd(header) + 1);
            }
            String stripped = raw.strip();
            if (stripped.isEmpty() || stripped.startsWith("#") || stripped.startsWith(";")) continue;
            int eq = raw.indexOf('=');
            boolean match = (eq < 0 ? raw : raw.substring(0, eq)).strip().equalsIgnoreCase(key);
            if (eq < 0) {
                if (match) values.add(Optional.empty());
                continue;
            }
            StringBuilder joined = match ? new StringBuilder() : null;
            i = readContinuation(lines, i, raw.substring(eq + 1), joined);
            if (match) values.add(Optional.of(decode(joined.toString())));
        }
        return values;
    }

    /** Returns -1 if {@code s} ends without continuation, or 0/1 for continuing unquoted/quoted. */
    private static int continuationState(String s, boolean quoted) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') quoted = !quoted;
            else if (!quoted && (c == '#' || c == ';')) return -1;
            else if (c == '\\') {
                if (i == s.length() - 1) return quoted ? 1 : 0;
                i++;
            }
        }
        return -1;
    }

    /** Advances past any continuation lines of the entry at {@code start}, appending the raw joined value when {@code joined != null}. */
    private static int readContinuation(List<String> lines, int start, String afterEq, StringBuilder joined) {
        int i = start;
        String part = afterEq;
        boolean quoted = false;
        while (true) {
            int cont = continuationState(part, quoted);
            if (cont < 0) {
                if (joined != null) joined.append(part);
                return i;
            }
            if (joined != null) joined.append(part).append('\n'); // decode drops the escaped newline
            if (i + 1 >= lines.size()) return i;
            part = lines.get(++i);
            quoted = cont == 1;
        }
    }

    /**
     * Git value syntax (config.c parse_value): quotes group, backslash escapes, an escaped newline continues the line,
     * unquoted {@code #}/{@code ;} start a comment. As in Git 2.53, keep internal tabs and trim unquoted outer blanks.
     */
    private static String decode(String raw) {
        var out = new StringBuilder(raw.length());
        boolean quoted = false;
        int blanks = -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!quoted && (c == ' ' || c == '\t' || c == '\r')) {
                if (!out.isEmpty() && blanks < 0) blanks = i;
                continue;
            }
            if (!quoted && (c == '#' || c == ';')) break;
            if (blanks >= 0) {
                out.append(raw, blanks, i);
                blanks = -1;
            }
            if (c == '"') { quoted = !quoted; continue; }
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                // Git rejects other escapes; keeping them literal still reads URLs older regit wrote unescaped (C:\repos\x).
                // shortcut: such legacy paths containing \n, \t or \b still decode, re-add the remote if one breaks.
                switch (n) {
                    case '\n' -> {}
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'b' -> out.append('\b');
                    case '\\', '"' -> out.append(n);
                    default -> out.append('\\').append(n);
                }
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** Inverse of {@link #decode} for values regit writes. */
    private static String encode(String value) {
        String escaped = escape(value);
        boolean quote = !value.equals(value.strip()) || value.indexOf('#') >= 0 || value.indexOf(';') >= 0;
        return quote ? "\"" + escaped + "\"" : escaped;
    }

    /** Replace the last entry for {@code key} (the one readers see) with its continuation lines, or append one. */
    private static void setKey(List<String> lines, String key, String value) {
        int match = -1, matchEnd = -1;
        String matchHeader = null;
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i), header = null;
            if (i == 0) { // an entry may follow the header on the same line
                String stripped = raw.strip();
                int close = raw.indexOf(stripped) + headerEnd(stripped) + 1;
                header = raw.substring(0, close);
                raw = raw.substring(close);
            }
            String stripped = raw.strip();
            if (stripped.isEmpty() || stripped.startsWith("#") || stripped.startsWith(";")) continue;
            int eq = raw.indexOf('=');
            int end = eq < 0 ? i : readContinuation(lines, i, raw.substring(eq + 1), null);
            if ((eq < 0 ? raw : raw.substring(0, eq)).strip().equalsIgnoreCase(key)) {
                match = i;
                matchEnd = end;
                matchHeader = header;
            }
            i = end;
        }
        String entry = "\t" + key + " = " + value;
        if (match < 0) { lines.add(entry); return; }
        if (matchEnd > match) lines.subList(match + 1, matchEnd + 1).clear();
        if (matchHeader == null) lines.set(match, entry);
        else { lines.set(0, matchHeader); lines.add(1, entry); }
    }

    private static String serialize(List<Section> sections) {
        var out = new StringBuilder();
        for (Section s : sections) {
            for (String line : s.lines()) out.append(line).append('\n');
        }
        return out.toString();
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String unescape(String text) {
        var out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) out.append(text.charAt(++i));
            else out.append(c);
        }
        return out.toString();
    }
}
