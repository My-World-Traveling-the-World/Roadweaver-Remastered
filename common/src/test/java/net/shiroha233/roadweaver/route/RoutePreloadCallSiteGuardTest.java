package net.shiroha233.roadweaver.route;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/** 通过语法树检查预加载调用确实位于非空道路的成功分支，注释和相邻分支不能冒充保护。 */
public final class RoutePreloadCallSiteGuardTest {
    private RoutePreloadCallSiteGuardTest() {}
    private record Calls(int total, int unguarded) {}

    public static void main(String[] args) throws Exception {
        require(scan("class X { void x() { if (a.road()!=null) preloadRouteChunks(); } }").equals(new Calls(1, 0)),
                "合法成功分支应被识别");
        require(scan("class X { void x() { if (a.road()!=null) {} else preloadRouteChunks(); } }").equals(new Calls(1, 1)),
                "失败分支不能借用成功条件");
        require(scan("class X { void x() { /* if (a.road()!=null) preloadRouteChunks(); */ preloadRouteChunks(); } }")
                .equals(new Calls(1, 1)), "注释不得提供条件或伪造调用");
        var relative = Path.of("src/main/java/net/shiroha233/roadweaver/generation/RoadGenerationService.java");
        Path source = Files.isRegularFile(relative) ? relative : Path.of("common").resolve(relative);
        var calls = scan(Files.readString(source));
        require(calls.total() > 0 && calls.unguarded() == 0, "生产预加载必须位于实际道路成功分支 " + calls);
    }

    private static Calls scan(String source) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new AssertionError("源码守卫需要 JDK");
        var file = new SimpleJavaFileObject(URI.create("string:///Fixture.java"), javax.tools.JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignored) { return source; }
        };
        int[] counts = new int[2];
        try (var manager = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, manager, null, List.of("-proc:none"), null, List.of(file));
            for (var unit : task.parse()) new TreePathScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(MethodInvocationTree call, Void ignored) {
                    String name = call.getMethodSelect() instanceof MemberSelectTree member
                            ? member.getIdentifier().toString() : call.getMethodSelect().toString();
                    if (name.equals("preloadRouteChunks")) {
                        counts[0]++;
                        boolean protectedCall = false;
                        Tree child = call;
                        for (TreePath path = getCurrentPath().getParentPath(); path != null; path = path.getParentPath()) {
                            if (path.getLeaf() instanceof IfTree branch && branch.getThenStatement() == child
                                    && requiresRoad(branch.getCondition())) protectedCall = true;
                            child = path.getLeaf();
                        }
                        if (!protectedCall) counts[1]++;
                    }
                    return super.visitMethodInvocation(call, ignored);
                }
            }.scan(unit, null);
        }
        return new Calls(counts[0], counts[1]);
    }

    private static boolean requiresRoad(ExpressionTree condition) {
        if (condition instanceof ParenthesizedTree wrapped) return requiresRoad(wrapped.getExpression());
        if (!(condition instanceof BinaryTree binary)) return false;
        if (binary.getKind() == Tree.Kind.CONDITIONAL_AND)
            return requiresRoad(binary.getLeftOperand()) || requiresRoad(binary.getRightOperand());
        if (binary.getKind() != Tree.Kind.NOT_EQUAL_TO) return false;
        ExpressionTree value = binary.getLeftOperand().getKind() == Tree.Kind.NULL_LITERAL
                ? binary.getRightOperand() : binary.getRightOperand().getKind() == Tree.Kind.NULL_LITERAL
                ? binary.getLeftOperand() : null;
        return value instanceof MethodInvocationTree call && call.getMethodSelect() instanceof MemberSelectTree member
                && member.getIdentifier().contentEquals("road");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
