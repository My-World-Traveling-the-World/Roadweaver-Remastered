/* 文件职责：核对施工端口的区块参数与临时依赖异常边界，实际操作顺序由生产入口事件对拍覆盖。 */
package net.shiroha233.roadweaver.architecture;

import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.TryTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ConstructionStationSequenceTest {
    @Test
    void worldOperationsRetainTheChunkAndDeferredRetryBoundary() throws Exception {
        var compiler = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler());
        var calls = new HashMap<String, List<MethodInvocationTree>>();
        var guardedTunnels = new ArrayList<TryTree>();
        var chunkArgumentCounts = Map.of("access.tunnel", 8, "access.grade", 7, "access.pave", 1, "access.apply", 2);
        Path source = Path.of("src/main/java/net/shiroha233/roadweaver/pathlogic/construction/ConstructionStationWork.java");
        try (var manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, manager, null, List.of("-proc:none"), null,
                    manager.getJavaFileObjects(source));
            for (var unit : task.parse()) {
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitTry(TryTree tree, Void unused) {
                        if (tree.getCatches().stream().anyMatch(caught -> caught.getParameter()
                                .getType().toString().equals("RoadChunkPlan.Deferred"))) guardedTunnels.add(tree);
                        return super.visitTry(tree, unused);
                    }

                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
                        String name = tree.getMethodSelect().toString();
                        if (chunkArgumentCounts.containsKey(name)) {
                            calls.computeIfAbsent(name, key -> new ArrayList<>()).add(tree);
                        }
                        return super.visitMethodInvocation(tree, unused);
                    }
                }.scan(unit, null);
            }
        }
        for (var entry : chunkArgumentCounts.entrySet()) {
            var operations = calls.get(entry.getKey());
            assertNotNull(operations, entry.getKey());
            assertEquals(1, operations.size(), "施工端口只能调用一次 " + entry.getKey());
            var operation = operations.getFirst();
            assertEquals(entry.getValue().intValue(), operation.getArguments().size(), entry.getKey());
            var chunkArgument = operation.getArguments().getLast();
            if (entry.getKey().equals("access.pave")) {
                var request = assertInstanceOf(NewClassTree.class, chunkArgument);
                assertEquals("SegmentPaver.PaveRequest", request.getIdentifier().toString());
                assertEquals(15, request.getArguments().size());
                chunkArgument = request.getArguments().getLast();
            }
            assertEquals("currentChunk", chunkArgument.toString(), entry.getKey());
        }
        assertEquals(2, guardedTunnels.size(), "程序桥与隧道都须将临时依赖交回事务");
        for (var operation : guardedTunnels) {
            assertEquals(1, operation.getCatches().size());
            assertEquals("{releaseClaim.accept(i);throwunavailable;}", operation.getCatches().getFirst()
                    .getBlock().toString().replaceAll("\\s+", ""));
        }
        assertEquals(1, guardedTunnels.stream().filter(tree -> tree.getBlock().toString()
                .contains("access.proceduralBridgeResult")).count());
        var guarded = guardedTunnels.stream().filter(tree -> tree.getBlock().toString()
                .contains("access.tunnel")).findFirst().orElseThrow();
        assertTrue(guarded.getResources().isEmpty());
        assertNull(guarded.getFinallyBlock());
        assertEquals(1, guarded.getBlock().getStatements().size());
        assertEquals(calls.get("access.tunnel").getFirst() + ";",
                guarded.getBlock().getStatements().getFirst().toString());
        assertEquals(1, guarded.getCatches().size());
        var retry = guarded.getCatches().getFirst();
        assertEquals("RoadChunkPlan.Deferred", retry.getParameter().getType().toString());
        assertEquals("unavailable", retry.getParameter().getName().toString());
        assertEquals("{releaseClaim.accept(i);throwunavailable;}", retry.getBlock().toString().replaceAll("\\s+", ""),
                "临时依赖须只撤销本站认领并原样抛回事务");
    }
}
