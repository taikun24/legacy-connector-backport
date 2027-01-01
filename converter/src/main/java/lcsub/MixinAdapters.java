package lcsub;

import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import javax.lang.model.element.*;
import javax.lang.model.type.*;

/** Applies a row only after its upstream declaration and every Operation.call have matched. */
final class MixinAdapters {
    private static final String MIXIN = "org.spongepowered.asm.mixin.Mixin";
    private static final String OPERATION = "com.llamalad7.mixinextras.injector.wrapoperation.Operation";
    private static final Map<String, String> ANNOTATIONS = Map.of(
            "org.spongepowered.asm.mixin.injection.At", "At",
            "org.spongepowered.asm.mixin.injection.Inject", "Inject",
            "org.spongepowered.asm.mixin.injection.ModifyArg", "ModifyArg",
            "org.spongepowered.asm.mixin.injection.ModifyVariable", "ModifyVariable",
            "com.llamalad7.mixinextras.injector.ModifyReturnValue", "ModifyReturnValue",
            "com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod", "WrapMethod",
            "com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation", "WrapOperation",
            "com.llamalad7.mixinextras.sugar.Local", "Local",
            "javax.annotation.Nullable", "Nullable");

    private record Change(String before, String after, int count) {}

    private record Adapter(String id, String owner, String handler, String injector, Map<String, String> edits, List<Change> expressions,
            List<Change> calls) {}

    interface Editor {
        void replace(int start, int end, String rule, String text);
    }

    private final Map<String, List<Adapter>> byMixin = new HashMap<>();
    private Path requiredSource;

    static MixinAdapters read(Path file) throws IOException {
        MixinAdapters table = new MixinAdapters();
        if (!Files.exists(file)) return table;
        String mixin = null, owner = null, handler = null, injector = null;
        Map<String, String> edits = new LinkedHashMap<>();
        List<Change> expressions = new ArrayList<>(), calls = new ArrayList<>();
        int lineNumber = 0;
        for (String raw : Files.readAllLines(file)) {
            lineNumber++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split(" ", 2);
            String value = parts.length == 2 ? parts[1] : "";
            try {
                switch (parts[0]) {
                    case "source" -> {
                        if (mixin != null || table.requiredSource != null || value.isEmpty())
                            throw new IllegalArgumentException("expected one source root before the adapters");
                        table.requiredSource = file.toAbsolutePath().getParent().resolve(value).normalize();
                    }
                    case "mixin" -> {
                        if (mixin != null) throw new IllegalArgumentException("missing end");
                        String[] key = value.split(" ");
                        if (key.length != 2) throw new IllegalArgumentException("expected mixin and target owner");
                        mixin = key[0];
                        owner = key[1];
                    }
                    case "handler" -> {
                        if (handler != null || value.isEmpty()) throw new IllegalArgumentException("expected one handler");
                        handler = value;
                    }
                    case "injector" -> {
                        if (injector != null || value.isEmpty()) throw new IllegalArgumentException("expected one injector");
                        injector = value;
                    }
                    case "call", "expr" -> {
                        String[] pair = value.split(" => ", 2);
                        int count = 1;
                        String before = pair[0];
                        if (parts[0].equals("call")) {
                            int space = before.indexOf(' ');
                            count = Integer.parseInt(before.substring(0, space));
                            before = before.substring(space + 1);
                        }
                        if (count < 1 || before.isEmpty()) throw new IllegalArgumentException("invalid expression count or shape");
                        (parts[0].equals("call") ? calls : expressions).add(new Change(before, pair.length == 2 ? pair[1] : before, count));
                    }
                    case "end" -> {
                        if (mixin == null || handler == null || injector == null) throw new IllegalArgumentException("incomplete adapter");
                        String id = "mixin adapter " + mixin + "#" + handler.substring(handler.lastIndexOf(' ', handler.indexOf('(')) + 1, handler.indexOf('('));
                        List<Adapter> rows = table.byMixin.computeIfAbsent(mixin, k -> new ArrayList<>());
                        if (rows.stream().anyMatch(row -> row.id.equals(id))) throw new IllegalArgumentException("duplicate adapter " + id);
                        rows.add(new Adapter(id, owner, handler, injector, Map.copyOf(edits), List.copyOf(expressions), List.copyOf(calls)));
                        mixin = owner = handler = injector = null;
                        edits.clear();
                        expressions.clear();
                        calls.clear();
                    }
                    default -> {
                        String[] pair = line.split(" => ", 2);
                        if (pair.length != 2 || !pair[0].matches("method|target|return|instance|prepend|type \\w+|drop \\w+")
                                || edits.putIfAbsent(pair[0], pair[1]) != null) throw new IllegalArgumentException("invalid or duplicate edit");
                    }
                }
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                throw new IOException(file + ":" + lineNumber + ": " + e.getMessage(), e);
            }
        }
        if (mixin != null || handler != null || injector != null || !edits.isEmpty() || !expressions.isEmpty() || !calls.isEmpty())
            throw new IOException(file + ": missing end");
        if (!table.byMixin.isEmpty() && table.requiredSource == null) throw new IOException(file + ": missing source root");
        return table;
    }

    List<String> unused(Set<String> applied) {
        return byMixin.values().stream().flatMap(List::stream).map(Adapter::id).filter(id -> !applied.contains(id)).sorted().toList();
    }

    boolean requiredFor(Path source) {
        return source.toAbsolutePath().normalize().equals(requiredSource);
    }

    void apply(String mixin, MethodTree node, ExecutableElement method, TreePath path, Trees trees, String source, Editor editor) {
        List<Adapter> rows = byMixin.get(mixin);
        if (rows == null || node.getBody() == null || !(path.getParentPath().getLeaf() instanceof ClassTree declaration)) return;
        Shape shape = new Shape(path, trees);
        String signature = shape.signature(node, method);
        for (Adapter row : rows) {
            if (!row.handler.equals(signature) || !shape.targets(declaration, row.owner)) continue;
            List<? extends AnnotationTree> injectors = node.getModifiers().getAnnotations().stream()
                    .filter(a -> shape.annotation(a).equals(row.injector)).toList();
            if (injectors.size() != 1) continue;
            List<Edit> edits = shape.plan(row, node, method, injectors.getFirst(), source);
            if (edits == null) continue;
            edits.forEach(e -> editor.replace(e.start, e.end, row.id, e.text));
            return;
        }
    }

    private record Edit(int start, int end, String text) {}

    private static final class Shape {
        private final TreePath path;
        private final Trees trees;

        Shape(TreePath path, Trees trees) {
            this.path = path;
            this.trees = trees;
        }

        private Element element(Tree tree) {
            TreePath child = TreePath.getPath(path.getCompilationUnit(), tree);
            return child == null ? null : trees.getElement(child);
        }

        private String annotationType(AnnotationTree tree) {
            return element(tree.getAnnotationType()) instanceof TypeElement type ? type.getQualifiedName().toString() : "";
        }

        private String annotation(AnnotationTree tree) {
            String qualified = annotationType(tree);
            return "@" + ANNOTATIONS.getOrDefault(qualified, qualified) + tree.getArguments().stream().map(arg -> {
                if (arg instanceof AssignmentTree a) return a.getVariable() + " = " + annotationValue(a.getExpression());
                return "value = " + annotationValue(arg);
            }).collect(Collectors.joining(", ", "(", ")"));
        }

        private String annotationValue(ExpressionTree expression) {
            return expression instanceof AnnotationTree a ? annotation(a) : expression.toString();
        }

        private boolean targets(ClassTree declaration, String owner) {
            for (AnnotationTree annotation : declaration.getModifiers().getAnnotations()) {
                if (!annotationType(annotation).equals(MIXIN) || annotation.getArguments().size() != 1) continue;
                ExpressionTree arg = annotation.getArguments().getFirst();
                if (arg instanceof AssignmentTree a) {
                    if (!a.getVariable().toString().equals("value")) continue;
                    arg = a.getExpression();
                }
                if (arg instanceof NewArrayTree array && array.getInitializers() != null && array.getInitializers().size() == 1)
                    arg = array.getInitializers().getFirst();
                if (arg instanceof MemberSelectTree literal && literal.getIdentifier().contentEquals("class")
                        && element(literal.getExpression()) instanceof TypeElement type && type.getQualifiedName().contentEquals(owner)) return true;
            }
            return false;
        }

        private static String type(TypeMirror mirror) {
            return switch (mirror.getKind()) {
                case DECLARED -> {
                    DeclaredType declared = (DeclaredType) mirror;
                    String name = ((TypeElement) declared.asElement()).getQualifiedName().toString();
                    yield declared.getTypeArguments().isEmpty() ? name
                            : name + declared.getTypeArguments().stream().map(Shape::type).collect(Collectors.joining(", ", "<", ">"));
                }
                case ARRAY -> type(((ArrayType) mirror).getComponentType()) + "[]";
                default -> mirror.getKind().isPrimitive() || mirror.getKind() == TypeKind.VOID ? mirror.getKind().name().toLowerCase(Locale.ROOT) : "?";
            };
        }

        private String signature(MethodTree node, ExecutableElement method) {
            if (!node.getTypeParameters().isEmpty() || !node.getThrows().isEmpty() || node.getReceiverParameter() != null || method.isVarArgs()) return "";
            String modifiers = method.getModifiers().stream().sorted().map(Modifier::toString).collect(Collectors.joining(" "));
            List<String> parameters = new ArrayList<>();
            for (int i = 0; i < node.getParameters().size(); i++) {
                VariableTree p = node.getParameters().get(i);
                String annotations = p.getModifiers().getAnnotations().stream().map(a -> annotation(a) + " ").collect(Collectors.joining());
                parameters.add(annotations + type(method.getParameters().get(i).asType()) + " " + p.getName());
            }
            return modifiers + " " + type(method.getReturnType()) + " " + method.getSimpleName() + "(" + String.join(", ", parameters) + ")";
        }

        private List<Edit> plan(Adapter row, MethodTree node, ExecutableElement method, AnnotationTree injector, String source) {
            List<Edit> edits = new ArrayList<>();
            Map<String, List<Tree>> expressions = new HashMap<>(), calls = new HashMap<>();
            Map<Element, List<Tree>> references = new HashMap<>();
            Set<Element> operations = new HashSet<>();
            for (VariableElement p : method.getParameters()) {
                if (p.asType() instanceof DeclaredType d && ((TypeElement) d.asElement()).getQualifiedName().contentEquals(OPERATION)) operations.add(p);
            }
            Set<Tree> callReceivers = Collections.newSetFromMap(new IdentityHashMap<>());
            new TreePathScanner<Void, Void>() {
                @Override
                public Void scan(Tree tree, Void unused) {
                    if (tree instanceof ExpressionTree && row.expressions.stream().anyMatch(e -> e.before.equals(tree.toString())))
                        expressions.computeIfAbsent(tree.toString(), k -> new ArrayList<>()).add(tree);
                    return super.scan(tree, unused);
                }

                @Override
                public Void visitIdentifier(IdentifierTree tree, Void unused) {
                    Element e = trees.getElement(getCurrentPath());
                    if (method.getParameters().contains(e)) references.computeIfAbsent(e, k -> new ArrayList<>()).add(tree);
                    return super.visitIdentifier(tree, unused);
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
                    if (trees.getElement(getCurrentPath()) instanceof ExecutableElement called
                            && called.getSimpleName().contentEquals("call")
                            && ((TypeElement) called.getEnclosingElement()).getQualifiedName().contentEquals(OPERATION)) {
                        calls.computeIfAbsent(tree.toString(), k -> new ArrayList<>()).add(tree);
                        if (tree.getMethodSelect() instanceof MemberSelectTree select && operations.contains(element(select.getExpression())))
                            callReceivers.add(select.getExpression());
                    }
                    return super.visitMethodInvocation(tree, unused);
                }
            }.scan(new TreePath(path, node.getBody()), null);
            List<Tree> guarded = new ArrayList<>();
            if (callReceivers.size() != calls.values().stream().mapToInt(List::size).sum()
                    || operations.stream().flatMap(p -> references.getOrDefault(p, List.of()).stream()).anyMatch(t -> !callReceivers.contains(t))
                    || !changes(row.calls, calls, guarded, edits) || !calls.isEmpty() || !changes(row.expressions, expressions, guarded, edits)) return null;

            for (var entry : row.edits.entrySet()) {
                String key = entry.getKey(), value = entry.getValue();
                switch (key) {
                    case "return" -> edits.add(edit(node.getReturnType(), value));
                    case "method", "target" -> {
                        ExpressionTree annotation = key.equals("method") ? injector : argument(injector, "at");
                        if (!(annotation instanceof AnnotationTree a) || !(argument(a, key) instanceof LiteralTree)) return null;
                        edits.add(edit(argument(a, key), "\"" + value + "\""));
                    }
                    case "instance" -> {
                        int from = end(injector), to = start(node.getReturnType());
                        if (!source.substring(from, to).strip().equals("private static")) return null;
                        int modifier = source.lastIndexOf("static", to);
                        edits.add(new Edit(modifier, to, ""));
                    }
                    case "prepend" -> edits.add(new Edit(start(node.getBody()) + 1, start(node.getBody()) + 1, "\n        " + value));
                    default -> {
                        String[] parts = key.split(" ");
                        List<? extends VariableTree> params = node.getParameters();
                        int i = 0;
                        while (i < params.size() && !params.get(i).getName().contentEquals(parts[1])) i++;
                        if (i == params.size()) return null;
                        VariableTree p = params.get(i);
                        if (!value.equals("rebind") && references.getOrDefault(method.getParameters().get(i), List.of()).stream()
                                .anyMatch(t -> guarded.stream().noneMatch(g -> start(g) <= start(t) && end(t) <= end(g)))) return null;
                        if (parts[0].equals("type")) edits.add(edit(p.getType(), value));
                        else {
                            if (i + 1 < params.size()) edits.add(new Edit(start(p), start(params.get(i + 1)), ""));
                            else edits.add(new Edit(i == 0 ? start(p) : end(params.get(i - 1)), end(p), ""));
                        }
                    }
                }
            }
            edits.sort(Comparator.comparingInt(Edit::start).thenComparingInt(Edit::end));
            int lastEnd = 0;
            for (Edit e : edits) {
                if (e.start < lastEnd || e.end < e.start) return null;
                lastEnd = e.end;
            }
            return edits;
        }

        private boolean changes(List<Change> changes, Map<String, List<Tree>> matches, List<Tree> guarded, List<Edit> edits) {
            for (Change change : changes) {
                List<Tree> found = matches.remove(change.before);
                if (found == null || found.size() != change.count) return false;
                guarded.addAll(found);
                if (!change.before.equals(change.after)) found.forEach(t -> edits.add(edit(t, change.after)));
            }
            return true;
        }

        private static ExpressionTree argument(AnnotationTree tree, String key) {
            for (ExpressionTree a : tree.getArguments())
                if (a instanceof AssignmentTree assign && assign.getVariable().toString().equals(key)) return assign.getExpression();
            return null;
        }

        private int start(Tree tree) {
            return (int) trees.getSourcePositions().getStartPosition(path.getCompilationUnit(), tree);
        }

        private int end(Tree tree) {
            return (int) trees.getSourcePositions().getEndPosition(path.getCompilationUnit(), tree);
        }

        private Edit edit(Tree tree, String replacement) {
            return new Edit(start(tree), end(tree), replacement);
        }
    }
}
