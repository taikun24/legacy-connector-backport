package lcsub;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Copies the unmodified upstream sources and rewrites them for Forge 1.20.1: first by the typed rules ({@link TypedRules}), then by text.
 *
 * <p>{@code exclude.txt}: one regex per line, matched against the converted relative path; {@code path-regex :: content-regex} also asks for
 * a match in the converted text, {@code ! path-regex} keeps a file whatever the other lines say.
 * {@code absent.txt}: one regex per line, matched against the converted name of an excluded class: what the other sources do with such a class is
 * taken out ({@link TypedRewriter}); the uses of any other excluded class stay and do not compile.
 * {@code replace*.txt}: {@code regex => replacement} per line, applied in file-name and line order; a line {@code @path regex}
 * limits the lines below it to matching files, {@code @path} alone lifts the limit.
 */
public final class SourceConverter {
    record Rule(Pattern path, String literal, Pattern regex, String replacement, String line) {
    }

    /** Replacements that changed something. */
    private static final java.util.Set<String> USED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private record Exclude(Pattern path, Pattern content) {
    }

    /** source-root rules-dir out-dir overrides-dir report-dir file-with-the-1.21.1-class-path */
    public static void main(String[] args) throws IOException {
        convert(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]), Files.readString(Path.of(args[5])).strip());
    }

    /** Replaces the content of {@code out}; a file in {@code overrides} stands in for the converted one of the same path. */
    static void convert(Path source, Path rulesDir, Path out, Path overrides, Path report, String classpath) throws IOException {
        List<Exclude> excludes = new ArrayList<>();
        List<Pattern> kept = new ArrayList<>();
        for (String line : lines(rulesDir.resolve("exclude.txt"))) {
            if (line.startsWith("! ")) {
                kept.add(Pattern.compile(line.substring(2)));
                continue;
            }
            int i = line.indexOf(" :: ");
            excludes.add(i < 0 ? new Exclude(Pattern.compile(line), null)
                    : new Exclude(Pattern.compile(line.substring(0, i)), Pattern.compile(line.substring(i + 4))));
        }
        List<Rule> rules = rules(rulesDir);

        List<Path> files;
        try (Stream<Path> s = Files.walk(source)) {
            files = s.filter(p -> p.toString().endsWith(".java")).toList();
        }
        Files.createDirectories(out);
        Files.createDirectories(report);
        Map<Path, String> targets = new ConcurrentHashMap<>();
        List<String> excluded = Collections.synchronizedList(new ArrayList<>());
        files.parallelStream().forEach(file -> {
            String rel = apply(rules, "", source.relativize(file).toString().replace('\\', '/'), true);
            if (kept.stream().noneMatch(p -> p.matcher(rel).find())) {
                for (Exclude e : excludes) {
                    if (e.path.matcher(rel).find() && (e.content == null || e.content.matcher(apply(rules, rel, read(file), false)).find())) {
                        excluded.add(rel);
                        return;
                    }
                }
            }
            targets.put(file, rel);
        });

        Set<String> replaced = new HashSet<>();
        for (String rel : targets.values()) if (Files.exists(overrides.resolve(rel))) replaced.add(rel);
        TypedRules typed = TypedRules.read(rulesDir);
        MixinAdapters mixinAdapters = MixinAdapters.read(rulesDir.resolve("mixin-adapters.txt"));
        List<Pattern> absent = new ArrayList<>();
        for (String line : lines(rulesDir.resolve("absent.txt"))) absent.add(Pattern.compile(line));
        Set<String> left = new HashSet<>();
        for (String rel : excluded) left.add(rel.substring(0, rel.length() - 5).replace('/', '.'));
        TypedRewriter rewriter = new TypedRewriter(typed, mixinAdapters, name -> apply(rules, "", name, false), left::contains,
                name -> absent.stream().anyMatch(p -> p.matcher(name).find()));
        Map<Path, String> rewritten = rewriter.rewrite(targets.entrySet().stream().filter(e -> !replaced.contains(e.getValue()))
                .map(Map.Entry::getKey).sorted().toList(), source, classpath, report.resolve("upstream-errors.txt"));

        List<String> unmatchedAdapters = mixinAdapters.unused(rewriter.applied.keySet());
        if (mixinAdapters.requiredFor(source) && !unmatchedAdapters.isEmpty())
            throw new IOException("Required Mixin adapters did not match upstream:\n" + String.join("\n", unmatchedAdapters));

        targets.entrySet().parallelStream().forEach(e -> {
            String rel = e.getValue(), text = rewritten.get(e.getKey().toAbsolutePath());
            write(out.resolve(rel), replaced.contains(rel) ? read(overrides.resolve(rel))
                    : apply(rules, rel, text == null ? read(e.getKey()) : text.replace("\r\n", "\n"), false));
        });
        Set<Path> written = new HashSet<>();
        for (String rel : targets.values()) written.add(out.resolve(rel));
        try (Stream<Path> s = Files.walk(out)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) if (!written.contains(p)) Files.delete(p);
        }
        Collections.sort(excluded);
        Files.write(report.resolve("excluded.txt"), excluded);
        Files.write(report.resolve("targets.txt"), targets.keySet().stream().map(p -> source.relativize(p).toString().replace('\\', '/')).sorted().toList());
        Files.write(report.resolve("applied-rules.txt"), rewriter.applied.entrySet().stream().map(e -> e.getValue() + "\t" + e.getKey()).toList());
        for (Rule r : rules) if (!USED.contains(r.line)) typed.unused.add("replace " + r.line);
        typed.unused.addAll(unmatchedAdapters);
        Files.write(report.resolve("unused-rules.txt"), typed.unused);
        Files.write(report.resolve("absent.txt"), rewriter.absentUses);
        Files.write(report.resolve("chains.txt"), rewriter.openChains);
        Files.write(report.resolve("missing.txt"), rewriter.missing.entrySet().stream().map(e -> e.getValue().size() + "\t" + e.getKey() + "\t" + String.join(" ", e.getValue()))
                .sorted((a, b) -> Integer.parseInt(b.substring(0, b.indexOf('\t'))) - Integer.parseInt(a.substring(0, a.indexOf('\t')))).toList());
        System.out.println("converted " + targets.size() + " files (" + rewritten.size() + " by typed rules, " + replaced.size() + " overridden), excluded "
                + excluded.size() + ", uses of absent layers " + rewriter.absentUses.size() + ", unresolved upstream references " + rewriter.errors + ", unused rules " + typed.unused.size());
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Unchanged files keep their timestamps, so an incremental compile sees only what a rule changed. */
    private static void write(Path target, String text) {
        try {
            if (Files.exists(target) && Files.readString(target).equals(text)) return;
            Files.createDirectories(target.getParent());
            Files.writeString(target, text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String apply(List<Rule> rules, String rel, String text, boolean isPath) {
        for (Rule r : rules) {
            if (r.path != null && (isPath || !r.path.matcher(rel).find())) continue;
            String before = text;
            if (isPath) {
                if (r.literal != null) text = text.replace(r.literal.replace('.', '/'), r.replacement.replace('.', '/'));
            } else if (r.literal != null) {
                text = text.replace(r.literal, r.replacement);
            } else {
                text = r.regex.matcher(text).replaceAll(r.replacement);
            }
            if (!text.equals(before)) USED.add(r.line);
        }
        return text;
    }

    static List<Rule> rules(Path dir) throws IOException {
        List<Rule> rules = new ArrayList<>();
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.getFileName().toString().startsWith("replace")).sorted().toList();
        }
        for (Path f : files) {
            Pattern path = null;
            for (String line : lines(f)) {
                if (line.startsWith("@path")) {
                    String p = line.substring(5).trim();
                    path = p.isEmpty() ? null : Pattern.compile(p);
                    continue;
                }
                int i = line.indexOf(" => ");
                if (i < 0) throw new IOException(f + ": no ' => ' in: " + line);
                String from = line.substring(0, i), to = line.substring(i + 4).replace("\\n", "\n");
                if (to.equals("(nothing)")) to = "";
                // "= a.b.C => x.y.C" is literal and also rewrites the slash form of the name
                if (from.startsWith("= ")) {
                    from = from.substring(2);
                    rules.add(new Rule(path, from, null, to, line));
                    if (from.indexOf('.') >= 0) rules.add(new Rule(path, from.replace('.', '/'), null, to.replace('.', '/'), line));
                } else {
                    rules.add(new Rule(path, null, Pattern.compile(from, Pattern.MULTILINE), to, line));
                }
            }
        }
        return rules;
    }

    private static List<String> lines(Path file) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(file)) if (!line.isBlank() && !line.startsWith("#")) out.add(line);
        return out;
    }
}
