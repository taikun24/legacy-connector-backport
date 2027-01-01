import java.io.IOException;
import java.lang.classfile.*;
import java.lang.classfile.attribute.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.*;
import java.util.zip.*;

/**
 * MixinCheck.java MIXIN_CLASSES CLASSPATH_FILE...: looks up what compiled mixins name in the classes they are for. A mixin that names a method or an
 * instruction the game does not have compiles like any other, and with require = 0 the game does not say a word about it either.
 * {@code --refmap FILE --members FILE} in front: checks classes with SRG names, the way the game sees them outside the development environment.
 * {@code --baseline FILE} fails (exit 1) on any finding not recorded in FILE; {@code --update-baseline FILE} writes the current findings to FILE.
 * {@code --ignore-missing-target-prefix PREFIX} skips missing target classes for mixins whose internal name starts with PREFIX (e.g. optional mod compat).
 * Not checked: slices, ordinals, expressions, and what a mixin plugin leaves out.
 */
public final class MixinCheck {
    private static final Map<String, ClassModel> CACHE = new HashMap<>();
    private static final List<Object> PATH = new ArrayList<>();
    private static final Set<String> INJECTORS = Set.of("Inject", "WrapOperation", "Redirect", "ModifyArg", "ModifyArgs", "ModifyVariable", "ModifyConstant",
            "ModifyReturnValue", "ModifyExpressionValue", "WrapMethod", "WrapWithCondition");
    private static final List<String> IGNORE_MISSING_TARGET_PREFIXES = new ArrayList<>();
    private static int checked, bad;
    /** Of the mixin at hand: what its refmap makes of the names in its annotations. */
    private static Map<String, String> refmap = Map.of();
    private static final Map<String, Map<String, String>> REFMAPS = new HashMap<>();
    /** "owner name" to the SRG names, for the injectors of mixinplugin.interfaces. */
    private static final Map<String, List<String>> MEMBERS = new HashMap<>();

    public static void main(String[] a) throws IOException {
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, java.nio.charset.StandardCharsets.UTF_8));
        Path baseline = null, updateBaseline = null;
        while (a.length >= 2 && a[0].startsWith("--")) {
            switch (a[0]) {
                case "--refmap" -> refmaps(Files.readString(Path.of(a[1])));
                case "--members" -> {
                    for (String l : Files.readString(Path.of(a[1])).split("\\R")) {
                        String[] p = l.split("\t");
                        if (p.length >= 4 && p[0].equals("M")) MEMBERS.computeIfAbsent(p[1].replace('.', '/') + " " + p[2], k -> new ArrayList<>()).add(p[3]);
                    }
                }
                case "--baseline" -> baseline = Path.of(a[1]);
                case "--update-baseline" -> updateBaseline = Path.of(a[1]);
                case "--ignore-missing-target-prefix" -> IGNORE_MISSING_TARGET_PREFIXES.add(a[1]);
                default -> throw new IllegalArgumentException("Unknown option: " + a[0]);
            }
            a = Arrays.copyOfRange(a, 2, a.length);
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        for (int i = 1; i < a.length; i++) {
            Path f = Path.of(a[i]);
            if (Files.isDirectory(f)) { PATH.add(f); continue; }
            if (a[i].endsWith(".jar") && Files.exists(f)) { PATH.add(new ZipFile(f.toFile())); continue; }
            for (String line : Files.readString(f).split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                String[] parts = trimmed.contains(";") ? trimmed.split(";")
                        : (!isWindows && trimmed.contains(":")) ? trimmed.split(":") : new String[] { trimmed };
                for (String p : parts) {
                    if (p.isEmpty()) continue;
                    Path entry = Path.of(p);
                    if (Files.isDirectory(entry)) PATH.add(entry);
                    else if (Files.exists(entry)) PATH.add(new ZipFile(entry.toFile()));
                }
            }
        }
        PATH.add(FileSystems.getFileSystem(java.net.URI.create("jrt:/")).getPath("/modules/java.base"));
        Path root = Path.of(a[0]);
        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) { files = s.filter(p -> p.toString().endsWith(".class")).sorted().toList(); }
        Set<String> current = new TreeSet<>();
        Map<String, List<String>> byMixin = new LinkedHashMap<>();
        for (Path p : files) {
            ClassModel m = ClassFile.of().parse(Files.readAllBytes(p));
            var mixin = annotations(m).stream().filter(x -> simple(x).equals("Mixin")).findFirst().orElse(null);
            if (mixin == null) continue;
            checked++;
            List<String> out = new ArrayList<>();
            String mixinName = m.thisClass().asInternalName();
            refmap = REFMAPS.getOrDefault(mixinName, Map.of());
            check(m, mixin, out);
            List<String> distinct = out.stream().distinct().toList();
            if (distinct.isEmpty()) continue;
            bad++;
            byMixin.put(mixinName, distinct);
            for (String l : distinct) current.add(mixinName + "\t" + l);
        }
        if (updateBaseline != null) {
            if (updateBaseline.getParent() != null) Files.createDirectories(updateBaseline.getParent());
            List<String> lines = new ArrayList<>();
            lines.add("# Baselined remapped MixinCheck findings on packaged Forge 1.20.1 runtime jar.");
            lines.add("# Format: <mixinInternalName>\\t<finding>");
            lines.add("# Refresh intentionally with: tools/check-mixins.sh --update-baseline");
            lines.addAll(current);
            Files.writeString(updateBaseline, String.join("\n", lines) + "\n", java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("MixinCheck: wrote " + current.size() + " baseline finding(s) across " + bad + "/" + checked + " mixins to " + updateBaseline);
            return;
        }
        if (baseline != null) {
            Set<String> allowed = new TreeSet<>();
            if (Files.exists(baseline)) {
                for (String l : Files.readAllLines(baseline, java.nio.charset.StandardCharsets.UTF_8)) {
                    if (!l.isBlank() && !l.startsWith("#")) allowed.add(l);
                }
            }
            List<String> unexpected = current.stream().filter(e -> !allowed.contains(e)).toList();
            long baselined = current.size() - unexpected.size();
            long resolved = allowed.stream().filter(e -> !current.contains(e)).count();
            if (!unexpected.isEmpty()) {
                String lastMixin = null;
                for (String entry : unexpected) {
                    int tab = entry.indexOf('\t');
                    String mixinName = tab < 0 ? "" : entry.substring(0, tab);
                    String msg = tab < 0 ? entry : entry.substring(tab + 1);
                    if (!mixinName.equals(lastMixin)) {
                        System.out.println("## " + mixinName);
                        lastMixin = mixinName;
                    }
                    System.out.println("   " + msg);
                }
                System.out.println("MixinCheck: FAILED (" + unexpected.size() + " new finding(s), " + baselined + " baselined, " + resolved + " resolved; " + checked + " mixins checked)");
                System.exit(1);
            }
            System.out.println("MixinCheck: OK (0 new findings, " + baselined + " baselined, " + resolved + " resolved; " + checked + " mixins checked)");
            if (resolved > 0) System.out.println("MixinCheck: " + resolved + " baseline entry(ies) are now resolved; run tools/check-mixins.sh --update-baseline to tighten " + baseline);
            return;
        }
        for (var e : byMixin.entrySet()) {
            System.out.println("## " + e.getKey());
            for (String l : e.getValue()) System.out.println("   " + l);
        }
        System.out.println(checked + " mixins, " + bad + " with problems");
    }

    /** The "mappings" of a refmap: an object of objects of strings. */
    private static void refmaps(String json) {
        String mappings = json.substring(json.indexOf("\"mappings\""), json.contains("\"data\"") ? json.indexOf("\"data\"") : json.length());
        var each = Pattern.compile("\"([^\"]+)\": \\{([^}]*)}").matcher(mappings.substring(mappings.indexOf('{') + 1));
        while (each.find()) {
            var one = new HashMap<String, String>();
            for (var e = Pattern.compile("\"([^\"]+)\": \"([^\"]*)\"").matcher(each.group(2)); e.find();) one.put(e.group(1), e.group(2));
            REFMAPS.put(each.group(1), one);
        }
    }

    private static void check(ClassModel m, Annotation mixin, List<String> out) {
        String mixinName = m.thisClass().asInternalName();
        boolean ignoreMissingTarget = IGNORE_MISSING_TARGET_PREFIXES.stream().anyMatch(mixinName::startsWith);
        List<ClassModel> targets = new ArrayList<>();
        for (String t : names(mixin, "value")) add(targets, t.startsWith("L") ? t.substring(1, t.length() - 1) : t, ignoreMissingTarget, out);
        for (String t : names(mixin, "targets")) add(targets, t.replace('.', '/'), ignoreMissingTarget, out);
        if (targets.isEmpty()) return;
        for (FieldModel f : m.fields()) {
            for (Annotation x : annotations(f)) {
                if (!simple(x).equals("Shadow")) continue;
                List<String> all = new ArrayList<>(names(x, "aliases"));
                all.add(f.fieldName().stringValue().replaceFirst("^shadow\\$", ""));
                for (ClassModel t : targets) if (t.fields().stream().noneMatch(g -> all.contains(g.fieldName().stringValue()) && g.fieldType().equalsString(f.fieldType().stringValue())))
                    out.add("shadow field " + all.getLast() + " " + f.fieldType().stringValue() + " is not in " + name(t));
            }
        }
        for (MethodModel h : m.methods()) {
            for (Annotation x : annotations(h)) {
                String kind = simple(x), own = h.methodName().stringValue(), desc = h.methodType().stringValue();
                if (INJECTORS.contains(kind)) {
                    // an injector for several classes names methods that only some of them have: a name is missing when every class lacks it
                    Map<String, List<String>> missing = new LinkedHashMap<>();
                    for (ClassModel t : targets) {
                        List<String> one = new ArrayList<>();
                        injector(m, h, x, kind, t, one);
                        for (String l : one) {
                            if (l.contains(": no ")) missing.computeIfAbsent(l.replaceFirst(" in .*", ""), k -> new ArrayList<>()).add(l); else out.add(l);
                        }
                    }
                    missing.values().stream().filter(l -> l.size() >= targets.size()).forEach(l -> out.add(l.getFirst()));
                    continue;
                }
                for (ClassModel t : targets) {
                    switch (kind) {
                        case "Shadow", "Overwrite" -> {
                            List<String> all = new ArrayList<>(names(x, "aliases"));
                            all.add(own.replaceFirst("^shadow\\$", ""));
                            if (t.methods().stream().noneMatch(g -> all.contains(g.methodName().stringValue()) && g.methodType().equalsString(desc)))
                                out.add(kind.toLowerCase() + " method " + all.getLast() + desc + " is not in " + name(t));
                        }
                        case "Accessor" -> {
                            String n = target(x, own.replaceFirst("^.*\\$", "").replaceFirst("^(get|set|is)(?=[A-Z])", ""));
                            var type = h.methodTypeSymbol();
                            String want = type.parameterCount() == 0 ? type.returnType().descriptorString() : type.parameterType(0).descriptorString();
                            String d = Character.toLowerCase(n.charAt(0)) + n.substring(1);
                            if (t.fields().stream().noneMatch(g -> (g.fieldName().equalsString(n) || g.fieldName().equalsString(d)) && g.fieldType().equalsString(want)))
                                out.add("accessor field " + n + " " + want + " is not in " + name(t));
                        }
                        case "Invoker" -> {
                            String n = target(x, own.replaceFirst("^.*\\$", "").replaceFirst("^(call|invoke)(?=[A-Z])", ""));
                            String d = Character.toLowerCase(n.charAt(0)) + n.substring(1), args = desc.substring(0, desc.indexOf(')') + 1);
                            if (t.methods().stream().noneMatch(g -> (g.methodName().equalsString(n) || g.methodName().equalsString(d)) && (n.equals("<init>")
                                    ? g.methodType().stringValue().startsWith(args) : g.methodType().equalsString(desc)))) out.add("invoker method " + n + desc + " is not in " + name(t));
                        }
                        default -> {}
                    }
                }
            }
        }
    }

    private static void injector(ClassModel m, MethodModel h, Annotation x, String kind, ClassModel t, List<String> out) {
        boolean optional = x.elements().stream().anyMatch(e -> e.name().equalsString("require") && e.value() instanceof AnnotationValue.OfInt i && i.intValue() == 0);
        String where = (optional ? "" : "(required) ") + kind + " " + h.methodName().stringValue() + ": ";
        List<MethodModel> into = new ArrayList<>();
        boolean onInterface = x.className().stringValue().contains("/mixinplugin/interfaces/");
        List<String> absent = new ArrayList<>();
        for (String s : names(x, "method")) {
            List<String> all = new ArrayList<>(List.of(s));
            if (onInterface) for (String srg : MEMBERS.getOrDefault(t.thisClass().asInternalName() + " " + s.replaceFirst("\\(.*", ""), List.of())) all.add(srg + s.replaceFirst("^[^(]*", ""));
            var found = t.methods().stream().filter(g -> all.stream().anyMatch(n -> selects(n, g))).toList();
            if (found.isEmpty()) absent.add(where + "no method " + s + " in " + name(t) + "; has " + t.methods().stream()
                    .filter(g -> g.methodName().equalsString(s.replaceFirst("^L[^;]+;", "").replaceFirst("[(*].*", ""))).map(g -> g.methodName().stringValue() + g.methodType().stringValue()).toList());
            into.addAll(found);
        }
        // the annotation processor cannot name the methods of anonymous classes and lambdas: such a handler lists both the name in the development
        // environment and the SRG name, and one of them is there
        boolean bothNames = names(x, "method").stream().anyMatch(s -> s.startsWith("m_"));
        if (into.isEmpty() || !bothNames) out.addAll(absent);
        if (into.isEmpty()) return;
        // the parameters the handler gets from the injector itself: sugar ones at the end are looked up by MixinExtras
        List<ClassDesc> params = new ArrayList<>(h.methodTypeSymbol().parameterList());
        var sugar = h.findAttribute(Attributes.runtimeInvisibleParameterAnnotations()).map(RuntimeInvisibleParameterAnnotationsAttribute::parameterAnnotations).orElse(List.of());
        int keep = params.size();
        Set<Integer> coerce = new HashSet<>();
        for (int i = 0; i < sugar.size(); i++) for (Annotation s : sugar.get(i)) {
            if (simple(s).equals("Coerce")) coerce.add(i); else keep = Math.min(keep, i);
        }
        params = params.subList(0, keep);
        ClassDesc returns = h.methodTypeSymbol().returnType();
        if (kind.equals("WrapMethod")) {
            for (MethodModel g : into) {
                List<ClassDesc> want = g.methodTypeSymbol().parameterList();
                if (params.size() != want.size() + 1 || !fits(want, params, coerce) || !returns.equals(g.methodTypeSymbol().returnType()))
                    out.add(where + "handler " + h.methodType().stringValue() + " does not fit " + g.methodName().stringValue() + g.methodType().stringValue());
            }
            return;
        }
        if (kind.equals("Inject")) for (MethodModel g : into) {
            var type = g.methodTypeSymbol();
            boolean value = !type.returnType().equals(ConstantDescs.CD_void);
            int ci = -1;
            for (int i = 0; i < params.size(); i++) if (params.get(i).displayName().startsWith("CallbackInfo")) { ci = i; break; }
            if (ci < 0) out.add(where + "no CallbackInfo parameter");
            else if (params.get(ci).displayName().equals("CallbackInfoReturnable") != value)
                out.add(where + params.get(ci).displayName() + " for " + g.methodName().stringValue() + g.methodType().stringValue());
            else if (ci > 0 && (ci != type.parameterCount() || !fits(type.parameterList(), params, coerce)))
                out.add(where + "handler " + h.methodType().stringValue() + " does not fit " + g.methodName().stringValue() + g.methodType().stringValue());
        }
        for (Annotation c : nested(x, "constant")) {
            boolean any = into.stream().anyMatch(g -> constant(g, c));
            if (!any) out.add(where + "no constant " + describe(c) + " in " + names(x, "method"));
        }
        for (Annotation at : nested(x, "at")) {
            String v = value(at, ""), target = string(at, "target");
            if (target.isEmpty() || !(v.startsWith("INVOKE") || v.equals("FIELD") || v.equals("NEW"))) continue;
            Set<String> calls = new LinkedHashSet<>();
            List<Hit> hits = new ArrayList<>();
            for (MethodModel g : into) hits(g, v, target, hits, calls, t.thisClass().asSymbol());
            if (hits.isEmpty()) {
                out.add(where + "no " + v + " " + target + " in " + into.stream().map(g -> g.methodName().stringValue()).distinct().toList() + "; near: " + calls);
                continue;
            }
            for (Hit hit : hits) {
                List<ClassDesc> want = new ArrayList<>();
                switch (kind) {
                    case "WrapOperation", "Redirect" -> want.addAll(hit.args);
                    case "ModifyExpressionValue" -> want.add(hit.result);
                    default -> { continue; }
                }
                if (params.size() < want.size() + (kind.equals("WrapOperation") ? 1 : 0) || !fits(want, params, coerce) || !same(hit.result, returns))
                    out.add(where + "handler " + h.methodType().stringValue() + " does not fit " + hit.text);
            }
        }
        if (kind.equals("ModifyReturnValue")) for (MethodModel g : into) if (params.isEmpty() || !same(g.methodTypeSymbol().returnType(), params.getFirst()))
            out.add(where + "handler " + h.methodType().stringValue() + " does not fit " + g.methodName().stringValue() + g.methodType().stringValue());
    }

    private record Hit(List<ClassDesc> args, ClassDesc result, String text) {}

    private static void hits(MethodModel g, String at, String target, List<Hit> hits, Set<String> near, ClassDesc self) {
        String t = target.replace(" ", ""), owner = null;
        if (at.equals("NEW")) {
            String type = t.startsWith("(") ? t.substring(t.indexOf(')') + 1) : t;
            String cls = type.startsWith("L") && type.endsWith(";") ? type.substring(1, type.length() - 1) : type.replace('.', '/');
            for (var e : g.code().map(CodeModel::elementList).orElse(List.of())) if (e instanceof NewObjectInstruction n && n.className().asInternalName().equals(cls)) {
                // the constructor's arguments: the descriptor of the first <init> of that class
                for (var f : g.code().get().elementList()) if (f instanceof InvokeInstruction i && i.owner().asInternalName().equals(cls) && i.name().equalsString("<init>")
                        && (!t.startsWith("(") || i.type().stringValue().startsWith(t.substring(0, t.indexOf(')') + 1)))) {
                    hits.add(new Hit(i.typeSymbol().parameterList(), ClassDesc.ofInternalName(cls), "new " + cls + i.type().stringValue()));
                    return;
                }
            }
            return;
        }
        if (t.startsWith("L") && t.indexOf(';') > 0) {
            owner = t.substring(1, t.indexOf(';'));
            t = t.substring(t.indexOf(';') + 1);
        }
        int cut = at.equals("FIELD") ? t.indexOf(':') : t.indexOf('(');
        String name = cut < 0 ? t : t.substring(0, cut), desc = cut < 0 ? null : t.substring(at.equals("FIELD") ? cut + 1 : cut);
        for (var e : g.code().map(CodeModel::elementList).orElse(List.of())) {
            if (at.equals("FIELD") && e instanceof FieldInstruction f) {
                boolean match = f.name().equalsString(name);
                if (match && (owner == null || f.owner().asInternalName().equals(owner)) && (desc == null || f.type().equalsString(desc))) {
                    boolean isStatic = f.opcode() == Opcode.GETSTATIC || f.opcode() == Opcode.PUTSTATIC, put = f.opcode() == Opcode.PUTFIELD || f.opcode() == Opcode.PUTSTATIC;
                    List<ClassDesc> args = new ArrayList<>();
                    if (!isStatic) args.add(f.owner().asSymbol());
                    if (put) args.add(f.typeSymbol());
                    hits.add(new Hit(args, put ? ConstantDescs.CD_void : f.typeSymbol(), f.owner().asInternalName() + "." + name + ":" + f.type().stringValue()));
                } else if (match) near.add(f.owner().asInternalName() + "." + name + ":" + f.type().stringValue());
            } else if (!at.equals("FIELD") && e instanceof InvokeInstruction i) {
                boolean match = i.name().equalsString(name);
                if (match && (owner == null || i.owner().asInternalName().equals(owner)) && (desc == null || i.type().equalsString(desc))) {
                    List<ClassDesc> args = new ArrayList<>();
                    if (i.opcode() != Opcode.INVOKESTATIC) args.add(i.opcode() == Opcode.INVOKESPECIAL && !name.equals("<init>") ? self : i.owner().asSymbol());
                    args.addAll(i.typeSymbol().parameterList());
                    hits.add(new Hit(args, i.typeSymbol().returnType(), i.owner().asInternalName() + "." + name + i.type().stringValue()));
                } else if (match) near.add(i.owner().asInternalName() + "." + name + i.type().stringValue());
            }
        }
    }

    private static boolean constant(MethodModel g, Annotation c) {
        for (var e : c.elements()) {
            String k = e.name().stringValue();
            Object want = switch (e.value()) {
                case AnnotationValue.OfInt i -> i.intValue();
                case AnnotationValue.OfFloat i -> i.floatValue();
                case AnnotationValue.OfDouble i -> i.doubleValue();
                case AnnotationValue.OfLong i -> i.longValue();
                case AnnotationValue.OfString i -> i.stringValue();
                default -> null;
            };
            if (want == null || !k.endsWith("Value")) return true;
            boolean zero = want.equals(0);
            for (var i : g.code().map(CodeModel::elementList).orElse(List.of())) {
                if (i instanceof ConstantInstruction n && n.constantValue().equals(want)) return true;
                if (zero && i instanceof BranchInstruction b && b.opcode().name().matches("IF(LT|GE|GT|LE|EQ|NE)")) return true;
            }
            return false;
        }
        return true;
    }

    private static boolean selects(String s, MethodModel g) {
        String t = s.replace(" ", "").replaceFirst("^L[^;(]+;", "");
        int p = t.indexOf('(');
        String n = p < 0 ? t : t.substring(0, p), d = p < 0 ? null : t.substring(p);
        if (n.startsWith("/")) return Pattern.compile(n.replaceAll("^/|/$", "")).matcher(g.methodName().stringValue()).find();
        n = n.replaceFirst("\\{[^}]*}$|\\+$", "");
        boolean named = n.endsWith("*") ? g.methodName().stringValue().startsWith(n.substring(0, n.length() - 1)) : g.methodName().equalsString(n);
        return named && (d == null || g.methodType().equalsString(d));
    }

    private static boolean fits(List<ClassDesc> want, List<ClassDesc> have, Set<Integer> coerce) {
        if (have.size() < want.size()) return false;
        for (int i = 0; i < want.size(); i++) if (!coerce.contains(i) && !same(want.get(i), have.get(i))) return false;
        return true;
    }

    /** Equal; or an object of a class that is not public, which a handler takes as Object. */
    private static boolean same(ClassDesc want, ClassDesc have) {
        return want.equals(have) || !want.isPrimitive() && have.equals(ConstantDescs.CD_Object);
    }

    private static void add(List<ClassModel> targets, String name, boolean ignoreMissing, List<String> out) {
        ClassModel t = find(name);
        if (t == null) { if (!ignoreMissing) out.add("no class " + name); } else targets.add(t);
    }

    private static ClassModel find(String name) {
        if (CACHE.containsKey(name)) return CACHE.get(name);
        ClassModel m = null;
        try {
            for (Object p : PATH) {
                byte[] b = null;
                if (p instanceof Path d) { if (Files.exists(d.resolve(name + ".class"))) b = Files.readAllBytes(d.resolve(name + ".class")); }
                else { ZipFile z = (ZipFile) p; var e = z.getEntry(name + ".class"); if (e != null) b = z.getInputStream(e).readAllBytes(); }
                if (b != null) { m = ClassFile.of().parse(b); break; }
            }
        } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        CACHE.put(name, m);
        return m;
    }

    private static List<Annotation> annotations(AttributedElement e) {
        List<Annotation> out = new ArrayList<>();
        e.findAttribute(Attributes.runtimeInvisibleAnnotations()).ifPresent(a -> out.addAll(a.annotations()));
        e.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent(a -> out.addAll(a.annotations()));
        return out;
    }

    private static List<AnnotationValue> values(Annotation a, String key) {
        for (var e : a.elements()) if (e.name().equalsString(key)) return e.value() instanceof AnnotationValue.OfArray l ? l.values() : List.of(e.value());
        return List.of();
    }

    private static List<String> names(Annotation a, String key) {
        return values(a, key).stream().map(v -> v instanceof AnnotationValue.OfClass c ? c.className().stringValue() : v instanceof AnnotationValue.OfString s ? key.equals("targets") ? s.stringValue() : refmap.getOrDefault(s.stringValue(), s.stringValue()) : "").toList();
    }

    private static List<Annotation> nested(Annotation a, String key) {
        return values(a, key).stream().filter(v -> v instanceof AnnotationValue.OfAnnotation).map(v -> ((AnnotationValue.OfAnnotation) v).annotation()).toList();
    }

    private static String string(Annotation a, String key) {
        var l = names(a, key);
        return l.isEmpty() ? "" : l.getFirst();
    }

    /** The name of the member an accessor or invoker is for, by the refmap, which adds the type. */
    private static String target(Annotation a, String derived) {
        String s = value(a, derived), lower = Character.toLowerCase(derived.charAt(0)) + derived.substring(1);
        if (s.equals(derived)) s = refmap.getOrDefault(derived, refmap.getOrDefault(lower, derived));
        return s.replaceFirst("^L[^;]+;(?=.*[(:])", "").replaceFirst("[(:].*", "");
    }

    private static String value(Annotation a, String other) {
        String s = string(a, "value");
        return s.isEmpty() ? other : s;
    }

    private static String describe(Annotation c) {
        return c.elements().stream().map(e -> e.name().stringValue() + "=" + (e.value() instanceof AnnotationValue.OfConstant k ? k.resolvedValue() : e.value())).collect(Collectors.joining(","));
    }

    private static String simple(Annotation a) {
        String d = a.className().stringValue();
        return d.substring(Math.max(d.lastIndexOf('/'), d.lastIndexOf('$')) + 1, d.length() - 1);
    }

    private static String name(ClassModel t) {
        return t.thisClass().asInternalName().replaceFirst(".*/", "");
    }
}
