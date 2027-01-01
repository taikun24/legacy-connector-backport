package lcsub;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.*;
import javax.tools.*;

/**
 * Attributes the upstream sources against Minecraft 1.21.1 and rewrites the uses of members and types that have a rule.
 *
 * <p>It also takes out what the sources do with the classes of a layer that is left out and declared absent. A statement that calls such a
 * class, or hands an object, a field or a method of it to a call (a registration), goes. A value of it becomes the neutral one: the argument
 * of the same type that went in, else false, 0, an empty collection or null. Its types become Object. {@link #absentUses} lists every place.
 */
final class TypedRewriter {
    private record Edit(int start, int end, java.util.function.Supplier<String> text) {
    }

    private final TypedRules rules;
    private final MixinAdapters mixinAdapters;
    private Trees trees;
    private Types types;
    private Elements elements;
    private final Map<ExecutableElement, List<ExecutableElement>> overridden = new HashMap<>();
    int errors;
    final Map<String, Integer> applied = new TreeMap<>();

    /** file:line, what stood there, what it became. */
    final List<String> absentUses = new ArrayList<>();
    /** Calls a chain rule could not finish, or finished right after the call it is about: to be read by a person. */
    final List<String> openChains = new ArrayList<>();
    /** The members of classes that are neither converted nor absent, with the files that use them. */
    final Map<String, Set<String>> missing = new TreeMap<>();
    private final java.util.function.UnaryOperator<String> names;
    private final java.util.function.Predicate<String> excluded, absent;
    private final Map<String, String> renamed = new HashMap<>();
    /** By top-level class: 0 converted or not of upstream, 1 excluded, 2 absent. */
    private final Map<TypeElement, Integer> layers = new HashMap<>();

    /** {@code names} gives the converted name of an upstream class, which {@code excluded} and {@code absent} and the rules go by. */
    TypedRewriter(TypedRules rules, MixinAdapters mixinAdapters, java.util.function.UnaryOperator<String> names, java.util.function.Predicate<String> excluded,
            java.util.function.Predicate<String> absent) {
        this.rules = rules;
        this.mixinAdapters = mixinAdapters;
        this.names = names;
        this.excluded = excluded;
        this.absent = absent;
    }

    /** The rewritten text of every file that changes. {@code files} are attributed, other classes come from {@code sourceRoot} on demand. */
    Map<Path, String> rewrite(List<Path> files, Path sourceRoot, String classpath, Path diagnosticsLog) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<String> log = new ArrayList<>();
        DiagnosticListener<JavaFileObject> listener = d -> {
            if (d.getKind() == Diagnostic.Kind.ERROR) {
                errors++;
                log.add((d.getSource() == null ? "" : d.getSource().getName() + ":" + d.getLineNumber() + ": ") + d.getMessage(Locale.ENGLISH));
            }
        };
        Map<Path, String> out = new HashMap<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(listener, Locale.ENGLISH, java.nio.charset.StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, fm, listener,
                    List.of("--release", "21", "-proc:none", "-nowarn", "-implicit:none", "-Xmaxerrs", "100000", "-XDshould-stop.ifError=FLOW",
                            "-cp", classpath, "-sourcepath", sourceRoot.toString()), null, fm.getJavaFileObjectsFromPaths(files));
            trees = Trees.instance(task);
            types = task.getTypes();
            elements = task.getElements();
            List<CompilationUnitTree> units = new ArrayList<>();
            task.parse().forEach(units::add);
            task.analyze();
            for (CompilationUnitTree unit : units) {
                String text = new Unit(unit).rewrite();
                if (text != null) out.put(Path.of(unit.getSourceFile().toUri()), text);
            }
        }
        java.nio.file.Files.createDirectories(diagnosticsLog.toAbsolutePath().getParent());
        java.nio.file.Files.write(diagnosticsLog, log);
        return out;
    }

    private static String simple(TypeMirror t) {
        return switch (t.getKind()) {
            case ARRAY -> simple(((ArrayType) t).getComponentType()) + "[]";
            case DECLARED, ERROR -> ((DeclaredType) t).asElement().getSimpleName().toString();
            default -> t.toString();
        };
    }

    private String parameters(ExecutableElement m) {
        return m.getParameters().stream().map(p -> simple(types.erasure(p.asType()))).collect(Collectors.joining(",", "(", ")"));
    }

    private String owner(Element e) {
        return name((TypeElement) e.getEnclosingElement());
    }

    private String name(TypeElement t) {
        String n = t.getQualifiedName().toString();
        return n.contains("legacyconnector") ? renamed.computeIfAbsent(n, names) : n;
    }

    private int layer(TypeElement t) {
        while (t.getEnclosingElement() instanceof TypeElement outer) t = outer;
        return layers.computeIfAbsent(t, k -> {
            String n = name(k);
            return !n.contains("legacyconnector") || !excluded.test(n) ? 0 : absent.test(n) ? 2 : 1;
        });
    }

    private boolean isAbsent(Element type) {
        return type instanceof TypeElement t && layer(t) == 2;
    }

    private boolean isAbsent(TypeMirror t) {
        if (t == null) return false;
        if (t.getKind() == TypeKind.ARRAY) return isAbsent(((ArrayType) t).getComponentType());
        return t.getKind() == TypeKind.DECLARED && isAbsent(((DeclaredType) t).asElement());
    }

    /** The method itself, then the methods of supertypes it overrides. */
    private List<ExecutableElement> withOverridden(ExecutableElement m) {
        boolean widen = !rules.publics.isEmpty() && m.getModifiers().contains(Modifier.PROTECTED);
        if (!widen && !rules.methodNames.contains(m.getSimpleName().toString()) || m.getEnclosingElement().getKind() == ElementKind.PACKAGE) return List.of(m);
        return overridden.computeIfAbsent(m, k -> {
            List<ExecutableElement> l = new ArrayList<>(List.of(k));
            if (k.getModifiers().contains(Modifier.STATIC)) return l;
            TypeElement type = (TypeElement) k.getEnclosingElement();
            Deque<TypeMirror> todo = new ArrayDeque<>(types.directSupertypes(type.asType()));
            Set<String> seen = new HashSet<>();
            while (!todo.isEmpty()) {
                TypeMirror t = todo.poll();
                if (!(types.asElement(t) instanceof TypeElement s) || !seen.add(s.getQualifiedName().toString())) continue;
                for (Element e : s.getEnclosedElements()) {
                    if (e instanceof ExecutableElement x && x.getSimpleName().equals(k.getSimpleName()) && elements.overrides(k, x, type)) l.add(x);
                }
                todo.addAll(types.directSupertypes(t));
            }
            return l;
        });
    }

    private String className(TypeElement t) {
        return rules.className(name(t));
    }

    private final class Unit {
        private final CompilationUnitTree unit;
        private final String source;
        /** The path of the file, for rules that are for some files only. */
        private final String file;
        private final SourcePositions positions = trees.getSourcePositions();
        private final List<Edit> edits = new ArrayList<>();

        Unit(CompilationUnitTree unit) throws IOException {
            this.unit = unit;
            this.source = unit.getSourceFile().getCharContent(true).toString();
            this.file = Path.of(unit.getSourceFile().toUri()).toString().replace('\\', '/');
        }

        String rewrite() {
            new Scanner().scan(new TreePath(unit), null);
            if (edits.isEmpty()) return null;
            // outer edits first, so that an outer edit renders the inner ones through its placeholders
            edits.sort(Comparator.comparingInt(Edit::start).thenComparing(Comparator.comparingInt(Edit::end).reversed()));
            return withoutLeftOverImports(text(0, source.length()));
        }

        /** Drops the imports whose last use a rule has taken away: 1.20.1 may not have the type. */
        private String withoutLeftOverImports(String out) {
            Matcher m = Pattern.compile("(?m)^import [\\w.]+\\.(\\w+);\\R").matcher(out);
            String before = withoutComments(source), after = withoutComments(out);
            return m.replaceAll(r -> uses(before, r.group(1)) && !uses(after, r.group(1)) ? "" : Matcher.quoteReplacement(r.group()));
        }

        private static String withoutComments(String text) {
            return Pattern.compile("(?s:/\\*.*?\\*/)|(?m:^\\s*//.*$)").matcher(text).replaceAll("");
        }

        /** Whether the name stands there on its own: neither the import nor a type written with its package needs one. */
        private static boolean uses(String text, String name) {
            return Pattern.compile("(?<![\\w.])" + name + "\\b").matcher(text).find();
        }

        private int start(Tree t) {
            return (int) positions.getStartPosition(unit, t);
        }

        private int end(Tree t) {
            return (int) positions.getEndPosition(unit, t);
        }

        private String text(Tree t) {
            return text(start(t), end(t));
        }

        private String text(int from, int to) {
            StringBuilder b = new StringBuilder();
            int at = from;
            for (Edit e : edits) {
                if (e.start < at || e.end > to) continue;
                b.append(source, at, e.start).append(e.text.get());
                at = e.end;
            }
            return b.append(source, at, to).toString();
        }

        private void edit(int start, int end, String rule, java.util.function.Supplier<String> text) {
            if (start < 0 || end < start) return;
            for (Edit e : edits) if (e.start == start && e.end == end && end > start) return;
            edits.add(new Edit(start, end, text));
            applied.merge(rule, 1, Integer::sum);
        }

        /** Renders {@code template}; {@code self} is the qualifier text and may be null for an unqualified use. */
        private String fill(String template, java.util.function.Supplier<String> self, List<? extends ExpressionTree> args, String body) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < template.length(); i++) {
                char c = template.charAt(i);
                if (c != '$' || i > 0 && Character.isJavaIdentifierPart(template.charAt(i - 1))) {
                    b.append(c); // also the one within a name
                } else if (template.startsWith("$this", i)) {
                    b.append(self.get());
                    i += 4;
                } else if (template.startsWith("$body", i)) {
                    b.append(body == null ? "" : body);
                    i += 4;
                } else if (template.startsWith("$*", i)) {
                    b.append(args.stream().map(this::text).collect(Collectors.joining(", ")));
                    i++;
                } else {
                    int j = i + 1;
                    while (j < template.length() && Character.isDigit(template.charAt(j))) j++;
                    b.append(text(args.get(Integer.parseInt(template.substring(i + 1, j)) - 1)));
                    i = j - 1;
                }
            }
            return b.toString();
        }

        private final class Scanner extends TreePathScanner<Void, Void> {
            @java.lang.Override
            public Void visitImport(ImportTree node, Void p) {
                Tree q = node.getQualifiedIdentifier();
                if (!node.isStatic() && rules.classes.containsKey(q.toString())) {
                    // all of a package that moves: the uses get full names here too
                    edit(start(node), end(node), "import", () -> "");
                    return null;
                }
                Element e = trees.getElement(new TreePath(getCurrentPath(), q));
                if (node.isStatic()) {
                    Tree type = ((MemberSelectTree) q).getExpression();
                    e = trees.getElement(new TreePath(new TreePath(getCurrentPath(), q), type));
                }
                if (isAbsent(e)) {
                    edit(start(node), end(node), "absent layer", () -> "");
                    return null;
                }
                if (e instanceof TypeElement t) {
                    String to = className(t);
                    // the uses get the full name, so the import only has to go away
                    if (to != null) edit(start(node), end(node), "import", node.isStatic()
                            ? () -> "import static " + to + "." + ((MemberSelectTree) q).getIdentifier() + ";" : () -> "");
                }
                return null;
            }

            @java.lang.Override
            public Void visitIdentifier(IdentifierTree node, Void p) {
                if (takeOut(node)) return null;
                Element e = trees.getElement(getCurrentPath());
                if (e instanceof TypeElement t) type(node, t);
                else if (e instanceof VariableElement v && v.getKind().isField()) field(node, v, null);
                return super.visitIdentifier(node, p);
            }

            @java.lang.Override
            public Void visitMemberSelect(MemberSelectTree node, Void p) {
                if (takeOut(node)) return null;
                Element e = trees.getElement(getCurrentPath());
                if (e instanceof TypeElement t) type(node, t);
                else if (e instanceof VariableElement v && v.getKind().isField()) field(node, v, node.getExpression());
                return super.visitMemberSelect(node, p);
            }

            private void type(Tree node, TypeElement t) {
                if (isAbsent(t)) {
                    Tree user = getCurrentPath().getParentPath().getLeaf();
                    // nothing can stand in for a supertype or an annotation
                    if (!(user instanceof ClassTree) && !(user instanceof AnnotationTree)) edit(start(node), end(node), "absent layer", () -> "Object");
                    return;
                }
                String inherited = rules.superclasses.get(name(t));
                boolean qualifiesSuper = getCurrentPath().getParentPath().getLeaf() instanceof MemberSelectTree s && s.getExpression() == node && s.getIdentifier().contentEquals("super");
                if (inherited != null && (qualifiesSuper || isInherited(getCurrentPath()))) {
                    rules.used("super " + name(t));
                    edit(start(node), end(node), "super " + name(t), () -> inherited);
                    return;
                }
                String to = className(t);
                if (to == null) return;
                Integer keep = rules.arguments.get(name(t));
                if (keep != null && getCurrentPath().getParentPath().getLeaf() instanceof ParameterizedTypeTree q && q.getType() == node && keep < q.getTypeArguments().size()) {
                    // arguments the new type has no parameter for go
                    if (keep == 0) {
                        edit(start(q), end(q), "class " + t.getQualifiedName(), () -> to);
                        return;
                    }
                    int from = end(q.getTypeArguments().get(keep - 1)), until = end(q.getTypeArguments().get(q.getTypeArguments().size() - 1));
                    edit(from, until, "class " + t.getQualifiedName(), () -> "");
                }
                edit(start(node), end(node), "class " + t.getQualifiedName(), () -> to);
            }

            /** Whether the code around is in a class that is a subtype of {@code type}. */
            private boolean isInside(TypeElement type) {
                for (TreePath q = getCurrentPath(); q != null; q = q.getParentPath()) {
                    if (q.getLeaf() instanceof ClassTree && trees.getElement(q) instanceof TypeElement t && types.isSubtype(types.erasure(t.asType()), types.erasure(type.asType()))) return true;
                }
                return false;
            }

            /** The text a chain rule adds to the statement of the call chain {@code path}, or null. */
            private String chainEnd(TreePath path) {
                if (rules.chains.isEmpty()) return null;
                TreePath at = path;
                for (int calls = 0; at.getLeaf() instanceof MethodInvocationTree call && call.getMethodSelect() instanceof MemberSelectTree s; calls++) {
                    TreePath select = child(at, s);
                    if (!(trees.getElement(select) instanceof ExecutableElement m) || m.getKind() != ElementKind.METHOD) return null;
                    for (ExecutableElement x : withOverridden(m)) {
                        String key = owner(x) + "#" + x.getSimpleName(), end = rules.chains.get(key);
                        if (end == null || m.getReturnType().getKind() == TypeKind.VOID || isInside((TypeElement) x.getEnclosingElement())) continue;
                        rules.used("chain " + key);
                        finished.add(call);
                        if (calls == 0) open(call, "nothing follows");
                        return end;
                    }
                    at = child(select, s.getExpression());
                }
                return null;
            }

            private final Set<Tree> finished = Collections.newSetFromMap(new IdentityHashMap<>());

            private void open(Tree call, String why) {
                openChains.add(fileName() + ":" + unit.getLineMap().getLineNumber(start(call)) + "\t" + why + "\t" + source.substring(start(call), end(call)).replaceAll("\\s+", " "));
            }

            /** Whether a type stands behind extends, implements or in front of the body of an anonymous class. */
            private boolean isInherited(TreePath path) {
                TreePath user = path.getParentPath();
                Tree type = path.getLeaf();
                if (user.getLeaf() instanceof ParameterizedTypeTree p && p.getType() == type) {
                    type = p;
                    user = user.getParentPath();
                }
                if (user.getLeaf() instanceof ClassTree c) return c.getExtendsClause() == type || c.getImplementsClause().contains(type) || c.getPermitsClause().contains(type);
                return user.getLeaf() instanceof NewClassTree n && n.getIdentifier() == type && n.getClassBody() != null;
            }

            @java.lang.Override
            public Void visitLiteral(LiteralTree node, Void p) {
                if (node.getKind() == Tree.Kind.STRING_LITERAL) {
                    String was = source.substring(start(node), end(node)), to = rules.namesIn(was);
                    if (!to.equals(was)) edit(start(node), end(node), "names in strings", () -> to);
                }
                return super.visitLiteral(node, p);
            }

            @java.lang.Override
            public Void visitAssignment(AssignmentTree node, Void p) {
                if (trees.getElement(child(getCurrentPath(), node.getVariable())) instanceof VariableElement v && v.getEnclosingElement() instanceof TypeElement) {
                    String key = owner(v) + "#" + v.getSimpleName(), to = rules.member("assign", key, null, file);
                    if (to != null) edit(start(node), end(node), "assign " + key,
                            () -> fill(to, () -> self(v, node.getVariable() instanceof MemberSelectTree s ? s.getExpression() : null), List.of(node.getExpression()), null));
                }
                return super.visitAssignment(node, p);
            }

            @java.lang.Override
            public Void visitClass(ClassTree node, Void p) {
                if (trees.getElement(getCurrentPath()) instanceof TypeElement t && rules.additions.get(name(t)) instanceof List<String> more) {
                    rules.used("member " + name(t));
                    int at = end(node) - 1;
                    edit(at, at, "member " + name(t), () -> more.stream().map(m -> "\n    " + m + "\n").collect(Collectors.joining()));
                }
                return super.visitClass(node, p);
            }

            private void field(Tree node, VariableElement v, ExpressionTree qualifier) {
                if (!(v.getEnclosingElement() instanceof TypeElement)) return;
                String key = owner(v) + "#" + v.getSimpleName(), rule = rules.member("field", key, owner(v) + "#*", file);
                if (rule == null) return;
                String to = rule.replace("$name", v.getSimpleName());
                // a case label of an enum switch has to stay a simple name
                if (getCurrentPath().getParentPath().getLeaf().getKind() == Tree.Kind.CONSTANT_CASE_LABEL && v.getKind() == ElementKind.ENUM_CONSTANT) {
                    if (to.equals("null") && getCurrentPath().getParentPath().getParentPath().getLeaf() instanceof CaseTree c && c.getLabels().size() > 1) {
                        // a constant the target version does not have goes, with the comma before or after it
                        var labels = c.getLabels();
                        int i = labels.indexOf(getCurrentPath().getParentPath().getLeaf());
                        edit(i == 0 ? start(node) : end(labels.get(i - 1)), i == 0 ? start(labels.get(1)) : end(node), "field " + key, () -> "");
                        return;
                    }
                    edit(start(node), end(node), "field " + key, () -> to.substring(to.lastIndexOf('.') + 1));
                    return;
                }
                edit(start(node), end(node), "field " + key, () -> fill(to, () -> self(v, qualifier), List.of(), null));
            }

            private String self(Element member, ExpressionTree qualifier) {
                if (qualifier != null) return text(qualifier);
                if (member.getModifiers().contains(Modifier.STATIC)) {
                    String c = className((TypeElement) member.getEnclosingElement());
                    return c != null ? c : owner(member);
                }
                return "this";
            }

            @java.lang.Override
            public Void visitMethodInvocation(MethodInvocationTree node, Void p) {
                if (takeOut(node)) return null;
                ExpressionTree select = node.getMethodSelect();
                Element e = trees.getElement(new TreePath(getCurrentPath(), select));
                if (e instanceof ExecutableElement m && m.getKind() == ElementKind.METHOD) {
                    ExpressionTree qualifier = select instanceof MemberSelectTree s ? s.getExpression() : null;
                    // the implicit receiver of a call from an inner class is an outer instance
                    String implicit = qualifier == null && !m.getModifiers().contains(Modifier.STATIC) ? implicitReceiver(m) : null;
                    for (ExecutableElement x : withOverridden(m)) {
                        String base = owner(x) + "#" + x.getSimpleName(), key = base + parameters(x);
                        if (rules.chains.containsKey(base) && !finished.contains(node) && m.getReturnType().getKind() != TypeKind.VOID && !isInside((TypeElement) x.getEnclosingElement()))
                            open(node, "not a statement");
                        String own = rules.members.containsKey(key + "@own") && isInside((TypeElement) x.getEnclosingElement()) ? rules.member("method", key + "@own", null, file) : null;
                        String to = own != null ? own : rules.member("method", key, base + "(..)", file);
                        if (to == null) continue;
                        edit(start(node), end(node), "method " + key,
                                () -> fill(to, () -> implicit != null ? implicit : self(x, qualifier), node.getArguments(), null));
                        break;
                    }
                } else if (e instanceof ExecutableElement c && select instanceof IdentifierTree i && i.getName().contentEquals("super")) {
                    String base = owner(c), key = base + parameters(c), to = rules.member("init", key, base + "(..)");
                    if (to != null) edit(start(node), end(node), "init " + key, () -> "super(" + fill(to, () -> "", node.getArguments(), null) + ")");
                }
                return super.visitMethodInvocation(node, p);
            }

            private String implicitReceiver(ExecutableElement m) {
                boolean first = true;
                for (TreePath q = getCurrentPath(); q != null; q = q.getParentPath()) {
                    if (!(q.getLeaf() instanceof ClassTree) || !(trees.getElement(q) instanceof TypeElement t)) continue;
                    if (elements.getAllMembers(t).contains(m)) return first || t.getSimpleName().isEmpty() ? "this" : t.getSimpleName() + ".this";
                    first = false;
                }
                return "this";
            }

            @java.lang.Override
            public Void visitMemberReference(MemberReferenceTree node, Void p) {
                if (takeOut(node)) return null;
                Element e = trees.getElement(getCurrentPath());
                if (e instanceof ExecutableElement m && m.getKind() == ElementKind.METHOD) {
                    for (ExecutableElement x : withOverridden(m)) {
                        String base = owner(x) + "#" + x.getSimpleName(), key = base + parameters(x);
                        String to = rules.member("method", key, base + "(..)", file);
                        if (to == null) continue;
                        boolean isStatic = x.getModifiers().contains(Modifier.STATIC);
                        boolean unbound = !isStatic && trees.getElement(new TreePath(getCurrentPath(), node.getQualifierExpression())) instanceof TypeElement;
                        edit(start(node), end(node), "method " + key, () -> {
                            List<String> names = new ArrayList<>();
                            for (int i = 0; i < x.getParameters().size(); i++) names.add("lcA" + (i + 1));
                            String call = to.replace("$*", String.join(", ", names));
                            for (int i = names.size(); i > 0; i--) call = call.replace("$" + i, names.get(i - 1));
                            call = call.replace("$this", unbound ? "lcSelf" : text(node.getQualifierExpression()));
                            if (unbound) names.add(0, "lcSelf");
                            return "((" + String.join(", ", names) + ") -> " + call + ")";
                        });
                        break;
                    }
                }
                return super.visitMemberReference(node, p);
            }

            @java.lang.Override
            public Void visitNewClass(NewClassTree node, Void p) {
                if (takeOut(node)) return null;
                if (trees.getElement(getCurrentPath()) instanceof ExecutableElement c && node.getEnclosingExpression() == null) {
                    // an anonymous class has a constructor of its own; its supertype's is the one with the rule
                    TypeElement type = node.getClassBody() == null ? (TypeElement) c.getEnclosingElement()
                            : trees.getElement(new TreePath(getCurrentPath(), node.getIdentifier())) instanceof TypeElement t ? t : (TypeElement) c.getEnclosingElement();
                    String base = type.getQualifiedName().toString(), key = base + parameters(c);
                    String to = rules.member("new", key, base + "(..)");
                    if (to != null && (node.getClassBody() == null || to.contains("$body"))) {
                        String kept = null;
                        edit(start(node), end(node), "new " + key, () -> fill(to, () -> kept, node.getArguments(),
                                node.getClassBody() == null ? "" : " " + body(node)));
                    }
                }
                return super.visitNewClass(node, p);
            }

            // ---------------------------------------------------------- layers that are not there

            private TreePath child(TreePath path, Tree tree) {
                return new TreePath(path, tree);
            }

            /** Whether the value of an expression comes from an absent layer, so that no more than its neutral value is left of it. */
            private boolean fromAbsent(TreePath path) {
                Tree node = path.getLeaf();
                if (node instanceof ParenthesizedTree x) return fromAbsent(child(path, x.getExpression()));
                if (node instanceof ArrayAccessTree x) return fromAbsent(child(path, x.getExpression()));
                if (node instanceof InstanceOfTree x) {
                    Tree type = x.getType() != null ? x.getType() : x.getPattern();
                    return isAbsent(trees.getTypeMirror(child(path, type instanceof BindingPatternTree b ? b.getVariable() : type)))
                            || fromAbsent(child(path, x.getExpression()));
                }
                if (node instanceof TypeCastTree x) return isAbsent(trees.getTypeMirror(child(path, x.getType()))) || fromAbsent(child(path, x.getExpression()));
                if (node instanceof NewClassTree x) return isAbsent(trees.getElement(child(path, x.getIdentifier())));
                if (node instanceof MethodInvocationTree x) {
                    TreePath select = child(path, x.getMethodSelect());
                    if (!(trees.getElement(select) instanceof ExecutableElement m) || m.getKind() != ElementKind.METHOD || ruled(m)) return false;
                    uses(m);
                    if (isAbsent(m.getEnclosingElement()) || isAbsent(trees.getTypeMirror(path))) return true;
                    if (!(x.getMethodSelect() instanceof MemberSelectTree s)) return false;
                    TreePath receiver = child(select, s.getExpression());
                    // an empty collection can be asked like any other
                    return fromAbsent(receiver) && !isNeutralObject(receiver);
                }
                if (node instanceof MemberReferenceTree x) {
                    if (!(trees.getElement(path) instanceof ExecutableElement m) || ruled(m)) return false;
                    uses(m);
                    return isAbsent(m.getEnclosingElement()) || fromAbsent(child(path, x.getQualifierExpression()));
                }
                if (node instanceof MemberSelectTree || node instanceof IdentifierTree) {
                    Element e = trees.getElement(path);
                    if (node instanceof MemberSelectTree s && s.getIdentifier().contentEquals("class")) return isAbsent(trees.getElement(child(path, s.getExpression())));
                    if (!(e instanceof VariableElement v)) return false;
                    if (v.getEnclosingElement() instanceof TypeElement t) {
                        if (rules.members.containsKey(owner(v) + "#" + v.getSimpleName())) return false;
                        uses(v);
                        if (isAbsent(t)) return true;
                    }
                    return isAbsent(v.asType()) || node instanceof MemberSelectTree s && fromAbsent(child(path, s.getExpression()));
                }
                return false;
            }

            private boolean isNeutralObject(TreePath path) {
                if (path.getLeaf() instanceof MethodInvocationTree call && sameArgument(path, call) != null) return true;
                TypeMirror t = path.getLeaf() instanceof ExpressionTree ? trees.getTypeMirror(path) : null;
                return t != null && t.getKind() == TypeKind.DECLARED && neutral(t).endsWith("()");
            }

            /** Whether a call goes to an absent layer or to what one of its calls returns. */
            private boolean callsAbsent(TreePath path) {
                if (fromAbsent(path)) return true;
                return path.getLeaf() instanceof MethodInvocationTree call && call.getMethodSelect() instanceof MemberSelectTree s
                        && callsAbsent(child(child(path, s), s.getExpression()));
            }

            /** The one argument a method of an absent layer would have given back, changed or not; null if there is none. */
            private ExpressionTree sameArgument(TreePath path, MethodInvocationTree call) {
                if (!(trees.getElement(child(path, call.getMethodSelect())) instanceof ExecutableElement m) || !isAbsent(m.getEnclosingElement())
                        || m.getReturnType().getKind() != TypeKind.DECLARED || m.isVarArgs()) return null;
                // a string is as often a name for something else
                if (((TypeElement) ((DeclaredType) m.getReturnType()).asElement()).getQualifiedName().contentEquals("java.lang.String")) return null;
                ExpressionTree same = null;
                for (int i = 0; i < m.getParameters().size(); i++) {
                    if (!types.isSameType(types.erasure(m.getParameters().get(i).asType()), types.erasure(m.getReturnType()))) continue;
                    if (same != null) return null;
                    same = call.getArguments().get(i);
                }
                return same;
            }

            private boolean ruled(ExecutableElement m) {
                String base = m.getEnclosingElement() instanceof TypeElement ? owner(m) + "#" + m.getSimpleName() : "";
                return rules.members.containsKey(base + "(..)") || rules.members.containsKey(base + parameters(m));
            }

            private void uses(Element member) {
                if (member.getEnclosingElement() instanceof TypeElement t && layer(t) == 1)
                    missing.computeIfAbsent(name(t) + "#" + member.getSimpleName(), k -> new TreeSet<>()).add(fileName());
            }

            private String fileName() {
                String n = unit.getSourceFile().getName().replace('\\', '/');
                return n.substring(n.lastIndexOf('/') + 1);
            }

            private void report(Tree node, String to) {
                String was = source.substring(start(node), end(node)).replaceAll("\\s+", " ");
                absentUses.add(fileName() + ":" + unit.getLineMap().getLineNumber(start(node)) + "\t" + (was.length() > 200 ? was.substring(0, 200) + "..." : was) + "\t" + to);
            }

            /** Puts the neutral value in the place of an expression of an absent layer. */
            private boolean takeOut(ExpressionTree node) {
                TreePath path = getCurrentPath();
                if (!fromAbsent(path)) return false;
                ExpressionTree same = node instanceof MethodInvocationTree call ? sameArgument(path, call) : null;
                if (same != null) {
                    scan(same, null);
                    edit(start(node), end(node), "absent layer", () -> text(same));
                    report(node, "the argument " + source.substring(start(same), end(same)));
                    return true;
                }
                String to = node instanceof MemberReferenceTree ? neutralFunction(trees.getTypeMirror(path))
                        : neutral(node instanceof NewClassTree ? null : trees.getTypeMirror(path));
                edit(start(node), end(node), "absent layer", () -> to);
                report(node, to);
                return true;
            }

            private String neutral(TypeMirror t) {
                if (t == null) return "null";
                switch (t.getKind()) {
                    case BOOLEAN: return "false";
                    case INT: return "0";
                    case BYTE, SHORT, CHAR, LONG, FLOAT, DOUBLE: return "(" + t + ") 0";
                    case ARRAY: return "(" + typeText(t) + ") null";
                    case DECLARED: break;
                    default: return "null";
                }
                return switch (((TypeElement) ((DeclaredType) t).asElement()).getQualifiedName().toString()) {
                    case "java.util.Optional" -> "java.util.Optional.empty()";
                    case "java.util.List", "java.util.Collection", "java.lang.Iterable" -> "java.util.List." + witness(t) + "of()";
                    case "java.util.Set" -> "java.util.Set." + witness(t) + "of()";
                    case "java.util.Map" -> "java.util.Map." + witness(t) + "of()";
                    case "java.util.stream.Stream" -> "java.util.stream.Stream.empty()";
                    default -> "(" + typeText(t) + ") null";
                };
            }

            /** The type arguments, where none of them needs a new name: a loop over an empty collection has nothing else to go by. */
            private String witness(TypeMirror t) {
                var arguments = ((DeclaredType) t).getTypeArguments();
                if (arguments.isEmpty() || !arguments.stream().allMatch(a -> a.toString().matches("java\\.[\\w.]+"))) return "";
                return arguments.stream().map(Object::toString).collect(java.util.stream.Collectors.joining(", ", "<", ">"));
            }

            private String typeText(TypeMirror t) {
                if (t instanceof ArrayType a) return typeText(a.getComponentType()) + "[]";
                if (!(t instanceof DeclaredType d)) return types.erasure(t).toString();
                TypeElement e = (TypeElement) d.asElement();
                if (isAbsent(e) || e.getSimpleName().isEmpty()) return "Object";
                String to = className(e);
                return to != null ? to : e.getQualifiedName().toString();
            }

            /** Whether a call only makes something of an absent layer known to somebody. */
            private boolean registersAbsent(TreePath path) {
                if (!(path.getLeaf() instanceof MethodInvocationTree call)) return false;
                if (!(trees.getElement(child(path, call.getMethodSelect())) instanceof ExecutableElement m) || m.getKind() != ElementKind.METHOD) return false;
                for (ExpressionTree arg : call.getArguments()) {
                    TreePath a = child(path, arg);
                    if (arg instanceof LambdaExpressionTree l && l.getBodyKind() == LambdaExpressionTree.BodyKind.EXPRESSION) {
                        a = child(a, l.getBody());
                        if (fromAbsent(a)) return true;
                    } else if ((arg instanceof MemberReferenceTree || arg instanceof NewClassTree || arg instanceof MemberSelectTree) && fromAbsent(a)) {
                        return true;
                    }
                }
                return call.getMethodSelect() instanceof MemberSelectTree s && registersAbsent(child(child(path, s), s.getExpression()));
            }

            @java.lang.Override
            public Void visitExpressionStatement(ExpressionStatementTree node, Void p) {
                TreePath e = child(getCurrentPath(), node.getExpression());
                if (e.getLeaf() instanceof AssignmentTree a ? fromAbsent(child(e, a.getVariable())) : callsAbsent(e) || registersAbsent(e)) {
                    Tree parent = getCurrentPath().getParentPath().getLeaf();
                    boolean inList = parent instanceof BlockTree || parent instanceof CaseTree c && c.getCaseKind() == CaseTree.CaseKind.STATEMENT;
                    edit(start(node), end(node), "absent layer", () -> inList ? "" : "{}");
                    report(node, "(nothing)");
                    return null;
                }
                String end = chainEnd(e);
                if (end != null) edit(end(node.getExpression()), end(node), "chain", () -> end + ";");
                return super.visitExpressionStatement(node, p);
            }

            @java.lang.Override
            public Void visitLambdaExpression(LambdaExpressionTree node, Void p) {
                if (node.getBodyKind() == LambdaExpressionTree.BodyKind.EXPRESSION && callsAbsent(child(getCurrentPath(), node.getBody())) && isVoid(node)) {
                    edit(start(node.getBody()), end(node.getBody()), "absent layer", () -> "{}");
                    report(node.getBody(), "{}");
                    return scan(node.getParameters(), p);
                }
                if (node.getBodyKind() == LambdaExpressionTree.BodyKind.EXPRESSION && node.getBody() instanceof MethodInvocationTree && isVoid(node)) {
                    String end = chainEnd(child(getCurrentPath(), node.getBody()));
                    if (end != null) edit(end(node.getBody()), end(node.getBody()), "chain", () -> end);
                }
                lambdaResult(node);
                lambdaParameters(node);
                return super.visitLambdaExpression(node, p);
            }

            /** What the rule of a method does with its result, for a lambda that stands for the method. */
            private void lambdaResult(LambdaExpressionTree node) {
                ExecutableElement m = node.getBodyKind() == LambdaExpressionTree.BodyKind.EXPRESSION ? function(trees.getTypeMirror(getCurrentPath())) : null;
                if (m == null) return;
                for (ExecutableElement x : withOverridden(m)) {
                    String key = owner(x) + "#" + x.getSimpleName() + parameters(x);
                    TypedRules.Override o = rules.overrides.get(key);
                    if (o == null) continue;
                    rules.used("override " + key);
                    if (o.result() == null || o.result().matches(".*\\$\\d.*")) return;
                    String before = o.result().substring(0, o.result().indexOf("$r")), after = o.result().substring(before.length() + 2);
                    int from = start(node.getBody()), to = end(node.getBody());
                    edit(from, from, "override " + key, () -> before + "(");
                    edit(to, to, "override " + key, () -> ")" + after);
                    return;
                }
            }

            /** A lambda for a method whose parameters a rule changes: those that go are declared in the body. */
            private void lambdaParameters(LambdaExpressionTree node) {
                List<? extends VariableTree> ps = node.getParameters();
                ExecutableElement m = ps.isEmpty() ? null : function(trees.getTypeMirror(getCurrentPath()));
                if (m == null) return;
                for (ExecutableElement x : withOverridden(m)) {
                    String key = owner(x) + "#" + x.getSimpleName() + parameters(x);
                    TypedRules.Override o = rules.overrides.get(key);
                    if (o == null) continue;
                    if (o.delete() || o.parameters().size() == ps.size() && o.parameters().stream().allMatch(q -> q.matches("\\$\\d+"))) return;
                    rules.used("override " + key);
                    int from = source.indexOf('(', start(node)), to = source.lastIndexOf(')', source.indexOf("->", end(ps.get(ps.size() - 1))));
                    edit(from + 1, to, "override " + key, () -> o.parameters().stream()
                            .map(q -> q.matches("\\$\\d+") ? ps.get(Integer.parseInt(q.substring(1)) - 1).getName().toString() : q.substring(q.lastIndexOf(' ') + 1)).collect(Collectors.joining(", ")));
                    if (node.getBodyKind() == LambdaExpressionTree.BodyKind.STATEMENT && !o.locals().isEmpty()) {
                        int at = start(node.getBody()) + 1;
                        edit(at, at, "override " + key, () -> {
                            StringBuilder b = new StringBuilder();
                            o.locals().forEach((i, v) -> b.append(" var ").append(ps.get(i - 1).getName()).append(" = ").append(names(v, ps)).append(';'));
                            return b.toString();
                        });
                    }
                    return;
                }
            }

            private boolean isVoid(LambdaExpressionTree node) {
                ExecutableElement m = function(trees.getTypeMirror(getCurrentPath()));
                return m != null && m.getReturnType().getKind() == TypeKind.VOID;
            }

            /** The one abstract method of a functional interface. */
            private ExecutableElement function(TypeMirror t) {
                if (!(t instanceof DeclaredType d)) return null;
                for (Element e : elements.getAllMembers((TypeElement) d.asElement())) {
                    if (e instanceof ExecutableElement m && m.getModifiers().contains(Modifier.ABSTRACT)
                            && elements.getTypeElement("java.lang.Object").getEnclosedElements().stream().noneMatch(o -> o.getSimpleName().equals(m.getSimpleName())))
                        return m;
                }
                return null;
            }

            private String neutralFunction(TypeMirror t) {
                ExecutableElement m = function(t);
                if (m == null) return "null";
                List<String> names = new ArrayList<>();
                for (int i = 0; i < m.getParameters().size(); i++) names.add("lcA" + (i + 1));
                TypeMirror result = m.getReturnType();
                return "((" + String.join(", ", names) + ") -> " + (result.getKind() == TypeKind.VOID ? "{}" : neutral(result.getKind() == TypeKind.TYPEVAR ? null : result)) + ")";
            }

            @java.lang.Override
            public Void visitVariable(VariableTree node, Void p) {
                Element e = trees.getElement(getCurrentPath());
                if (e != null && e.getKind() == ElementKind.FIELD) {
                    boolean[] mentioned = {false};
                    new TreePathScanner<Void, Void>() {
                        @java.lang.Override
                        public Void scan(Tree t, Void q) {
                            if (t instanceof IdentifierTree || t instanceof MemberSelectTree) mentioned[0] |= isAbsent(trees.getElement(child(getCurrentPath(), t)));
                            return super.scan(t, q);
                        }
                    }.scan(child(getCurrentPath(), node.getType()), null);
                    if (mentioned[0] || node.getInitializer() != null && registersAbsent(child(getCurrentPath(), node.getInitializer()))) {
                        edit(start(node), end(node), "absent layer", () -> "");
                        report(node, "(nothing)");
                        return null;
                    }
                }
                return super.visitVariable(node, p);
            }

            @java.lang.Override
            public Void visitInstanceOf(InstanceOfTree node, Void p) {
                return takeOut(node) ? null : super.visitInstanceOf(node, p);
            }

            @java.lang.Override
            public Void visitTypeCast(TypeCastTree node, Void p) {
                return takeOut(node) ? null : super.visitTypeCast(node, p);
            }

            @java.lang.Override
            public Void visitArrayAccess(ArrayAccessTree node, Void p) {
                return takeOut(node) ? null : super.visitArrayAccess(node, p);
            }

            @java.lang.Override
            public Void visitBinary(BinaryTree node, Void p) {
                boolean not = node.getKind() == Tree.Kind.NOT_EQUAL_TO;
                List<ExpressionTree> sides = List.of(node.getLeftOperand(), node.getRightOperand());
                if ((not || node.getKind() == Tree.Kind.EQUAL_TO) && sides.stream().noneMatch(s -> s.getKind() == Tree.Kind.NULL_LITERAL)) {
                    for (ExpressionTree side : sides) {
                        if (!(trees.getTypeMirror(new TreePath(getCurrentPath(), side)) instanceof DeclaredType d)) continue;
                        String type = ((TypeElement) d.asElement()).getQualifiedName().toString(), to = rules.compare(type);
                        if (to == null) continue;
                        edit(start(node), end(node), "compare " + type, () -> (not ? "!" : "") + fill(to, () -> "", sides, null));
                        break;
                    }
                }
                return super.visitBinary(node, p);
            }

            private String body(NewClassTree node) {
                int from = node.getArguments().isEmpty() ? end(node.getIdentifier()) : end(node.getArguments().get(node.getArguments().size() - 1));
                return text(source.indexOf('{', from), end(node));
            }

            @java.lang.Override
            public Void visitMethod(MethodTree node, Void p) {
                boolean widened = false;
                if (node.getBody() != null && trees.getElement(getCurrentPath()) instanceof ExecutableElement m && m.getEnclosingElement() instanceof TypeElement) {
                    String base = owner(m) + "#" + m.getSimpleName(), key = base + parameters(m), body = rules.member("body", key, base + "(..)");
                    if ("delete".equals(body)) {
                        edit(start(node), end(node), "body " + key, () -> "");
                        return null;
                    }
                    if (body != null) {
                        edit(start(node.getBody()), end(node.getBody()), "body " + key, () -> names(body, node.getParameters()));
                        scan(node.getModifiers(), p);
                        scan(node.getReturnType(), p);
                        scan(node.getParameters(), p);
                        scan(node.getThrows(), p);
                        return null;
                    }
                }
                if (trees.getElement(getCurrentPath()) instanceof ExecutableElement m && m.getKind() == ElementKind.METHOD) {
                    mixinAdapters.apply(((TypeElement) m.getEnclosingElement()).getQualifiedName().toString(), node, m, getCurrentPath(), trees, source,
                            (from, to, rule, value) -> edit(from, to, rule, () -> value));
                    for (ExecutableElement x : withOverridden(m)) {
                        if (x == m) continue;
                        String key = owner(x) + "#" + x.getSimpleName() + parameters(x);
                        if (rules.publics.contains(owner(x)) && !widened && m.getModifiers().contains(Modifier.PROTECTED)) {
                            rules.used("public " + owner(x));
                            widened = true;
                            int access = source.indexOf("protected ", start(node));
                            if (!(rules.overrides.get(key) instanceof TypedRules.Override o && (o.isPublic() || o.delete()))) edit(access, access + 9, "public " + owner(x), () -> "public");
                        }
                        TypedRules.Override o = rules.overrides.get(key);
                        if (o == null) continue;
                        rules.used("override " + key);
                        if (o.delete()) {
                            edit(start(node), end(node), "override " + key, () -> "");
                            return null;
                        }
                        declaration(node, o, "override " + key);
                        break;
                    }
                }
                return super.visitMethod(node, p);
            }

            /** A rule's text with the names of the parameters for $1 and so on. */
            private String names(String value, List<? extends VariableTree> ps) {
                return Pattern.compile("\\$(\\d+)").matcher(value).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(ps.get(Integer.parseInt(m.group(1)) - 1).getName().toString()));
            }

            private void declaration(MethodTree node, TypedRules.Override o, String rule) {
                List<? extends VariableTree> ps = node.getParameters();
                int nameAt = source.indexOf(node.getName().toString(), end(node.getReturnType())), open = source.indexOf('(', nameAt);
                int close = source.indexOf(')', ps.isEmpty() ? open : end(ps.get(ps.size() - 1)));
                edit(nameAt, close + 1, rule, () -> o.name() + "(" + o.parameters().stream()
                        .map(q -> q.matches("\\$\\d+") ? text(ps.get(Integer.parseInt(q.substring(1)) - 1)) : q).collect(Collectors.joining(", ")) + ")");
                int access = source.indexOf("protected ", start(node));
                if (o.isPublic() && access >= 0 && access < nameAt) edit(access, access + 9, rule, () -> "public");
                if (o.returnType() != null) edit(start(node.getReturnType()), end(node.getReturnType()), rule, o::returnType);
                if (o.member() != null) {
                    for (AnnotationTree a : node.getModifiers().getAnnotations()) {
                        if (a.getAnnotationType().toString().endsWith("Override")) edit(start(a), end(a), rule, () -> "");
                    }
                    edit(end(node), end(node), rule, () -> o.member().equals("none") ? "" : "\n\n    @Override\n    " + o.member());
                }
                if (node.getBody() != null && "void".equals(o.returnType())) {
                    new TreeScanner<Void, Void>() {
                        @java.lang.Override
                        public Void visitReturn(ReturnTree r, Void q) {
                            edit(start(r), start(r.getExpression()), rule, () -> "{ Object lcResult = ");
                            edit(end(r.getExpression()), end(r), rule, () -> "; return; }");
                            return null;
                        }

                        @java.lang.Override
                        public Void visitLambdaExpression(LambdaExpressionTree l, Void q) {
                            return null;
                        }

                        @java.lang.Override
                        public Void visitClass(ClassTree c, Void q) {
                            return null;
                        }
                    }.scan(node.getBody(), null);
                }
                if (node.getBody() != null && o.result() != null) {
                    String wrap = names(o.result(), ps);
                    String before = wrap.substring(0, wrap.indexOf("$r")), after = wrap.substring(wrap.indexOf("$r") + 2);
                    new TreeScanner<Void, Void>() {
                        @java.lang.Override
                        public Void visitReturn(ReturnTree r, Void q) {
                            if (r.getExpression() == null) return null;
                            boolean simple = r.getExpression() instanceof IdentifierTree || r.getExpression() instanceof MemberSelectTree || r.getExpression() instanceof MethodInvocationTree;
                            edit(start(r), start(r.getExpression()), rule, () -> "return " + before + (simple ? "" : "("));
                            edit(end(r.getExpression()), end(r), rule, () -> (simple ? "" : ")") + after + ";");
                            return null;
                        }

                        @java.lang.Override
                        public Void visitLambdaExpression(LambdaExpressionTree l, Void q) {
                            return null;
                        }

                        @java.lang.Override
                        public Void visitClass(ClassTree c, Void q) {
                            return null;
                        }
                    }.scan(node.getBody(), null);
                }
                if (node.getBody() != null && !o.locals().isEmpty()) {
                    int at = start(node.getBody()) + 1;
                    edit(at, at, rule, () -> {
                        StringBuilder b = new StringBuilder();
                        o.locals().forEach((i, v) -> b.append(' ').append(text(ps.get(i - 1))).append(" = ").append(names(v, ps)).append(';'));
                        return b.toString();
                    });
                }
            }
        }
    }
}
