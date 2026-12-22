package net.shiroha233.roadweaver.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import javax.tools.ToolProvider;
import net.shiroha233.roadweaver.api.incoming.GreatWallReadinessApi;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadiness;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadinessRegistry;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 覆盖长城就绪API的成功、故障和等待状态。 */
class GreatWallReadinessApiTest {

    @Test
    void wallQueryFailureRechecksTheSiteAndPreservesCancellationAndFatalErrors() {
        try {
            var unavailable = new IllegalStateException("占地暂不可读");
            assertFalse(GreatWallRoadGuard.recoverQuery(unavailable, "point 1,64,2", () -> false));
            assertTrue(GreatWallRoadGuard.recoverQuery(unavailable, "point 1,70,2", () -> true));
            var pending = assertThrows(RoadChunkPlan.Deferred.class, () ->
                    GreatWallRoadGuard.recoverQuery(unavailable, "point 1,64,2", () -> { throw unavailable; }));
            assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(pending));
            var cancelled = new java.util.concurrent.CancellationException();
            assertSame(cancelled, assertThrows(java.util.concurrent.CancellationException.class,
                    () -> GreatWallRoadGuard.recoverQuery(new java.util.concurrent.CompletionException(cancelled),
                            "cancelled", () -> { throw new AssertionError("取消后不能继续查询"); })));
            var fatal = new AssertionError("查询失败");
            assertSame(fatal, assertThrows(AssertionError.class,
                    () -> GreatWallRoadGuard.recoverQuery(fatal, "fatal", () -> false)));
        } finally {
            GreatWallRoadGuard.resetDiagnostics();
        }
    }

    @Test
    void brokenCoarseTemplateQueryStillChecksTheActualColumnAndHeight() {
        var queries = new WallRoadAdapter.TemplateQueries() {
            @Override public boolean biomeExcludesRoad(int x, int z) { return x == 8 && z == 9; }
            @Override public boolean coarseMayAffect(int x, int z) { throw new IllegalStateException("粗筛不可用"); }
            @Override public boolean blocks(int x, int y, int z) { return x == 1 && y == 70 && z == 2; }
        };
        try {
            assertFalse(WallRoadAdapter.legacyTemplateOverlaps(1, 60, 2, 1, 64, 2, queries));
            assertTrue(WallRoadAdapter.legacyTemplateOverlaps(1, 68, 2, 1, 72, 2, queries));
            assertTrue(WallRoadAdapter.legacyTemplateOverlaps(8, 60, 9, 8, 64, 9, queries));
        } finally {
            GreatWallRoadGuard.resetDiagnostics();
        }
    }

    @Test
    void publicQueriesRecoverUsingIndependentColumnsAndRanges(@TempDir Path folder) throws Exception {
        try (var loader = linkedGuard(folder)) {
            var api = loader.loadClass("local.plaincraft.greatwall.api.WallRoadApi");
            var guard = loader.loadClass(GreatWallRoadGuard.class.getName());
            api.getField("pointFailure").setBoolean(null, true);
            assertFalse(query(guard, "blocks", 1, 64, 2));
            assertFalse(query(guard, "biomeExcludesRoad", 1, 2));
            assertFalse(query(guard, "blocksWithin", 1, 64, 2, 5));
            api.getField("entity").setBoolean(null, true);
            assertTrue(query(guard, "blocks", 1, 70, 2));
            assertFalse(query(guard, "blocks", 1, 64, 2), "实体高度之外仍应放行");
            assertTrue(query(guard, "blocksWithin", 1, 70, 2, 5));
            assertEquals(-2, api.getField("solidMinX").getInt(null), "范围接口自带两格余量，不能再次扩宽");
            api.getField("biome").setBoolean(null, true);
            assertTrue(query(guard, "blocks", 8, 1000, 9), "确认的长城群系仍整列停铺");

            api.getField("entity").setBoolean(null, false);
            api.getField("biome").setBoolean(null, false);
            api.getField("pointFailure").setBoolean(null, false);
            api.getField("rangeFailure").setBoolean(null, true);
            api.getField("coarseFailure").setBoolean(null, true);
            assertFalse(query(guard, "templateOverlaps", 1, 60, 2, 1, 64, 2));
            assertFalse(query(guard, "densityBlocks", 1, 64, 2), "粗筛故障后必须由实际列高决定");
            api.getField("entity").setBoolean(null, true);
            assertTrue(query(guard, "templateOverlaps", 1, 68, 2, 1, 72, 2));
        }
    }

    @Test
    void unresolvedPublicQueriesDeferPavingAndOnlySkipOptionalDecorations(@TempDir Path folder) throws Exception {
        try (var loader = linkedGuard(folder)) {
            var api = loader.loadClass("local.plaincraft.greatwall.api.WallRoadApi");
            var guard = loader.loadClass(GreatWallRoadGuard.class.getName());
            api.getField("pointFailure").setBoolean(null, true);
            api.getField("rangeFailure").setBoolean(null, true);
            assertThrows(RoadChunkPlan.Deferred.class, () -> query(guard, "blocks", 1, 64, 2));
            assertThrows(RoadChunkPlan.Deferred.class, () -> query(guard, "biomeExcludesRoad", 1, 2));
            assertThrows(RoadChunkPlan.Deferred.class, () -> query(guard, "templateOverlaps", 1, 60, 2, 1, 64, 2));
            var channel = loader.loadClass(GreatWallRoadGuard.Ch.class.getName());
            var blocksFor = guard.getMethod("blocksFor", channel, int.class, int.class, int.class);
            for (String name : Arrays.asList("DECO", "BUOY")) {
                assertTrue((boolean) blocksFor.invoke(null, channel.getField(name).get(null), 1, 64, 2));
            }
            var within = guard.getMethod("blocksWithinFor", channel, int.class, int.class, int.class, int.class);
            assertTrue((boolean) within.invoke(null, channel.getField("DECO").get(null), 1, 64, 2, 3));
            var failed = assertThrows(InvocationTargetException.class,
                    () -> blocksFor.invoke(null, channel.getField("SURFACE").get(null), 1, 64, 2));
            assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(failed.getCause()));
        }
    }

    @Test
    void unknownWallQueriesSkipTheRoadsideTemplateBeforeEnteringWorldGeneration(@TempDir Path folder) throws Exception {
        try (var loader = linkedGuard(folder)) {
            var api = loader.loadClass("local.plaincraft.greatwall.api.WallRoadApi");
            api.getField("pointFailure").setBoolean(null, true);
            api.getField("rangeFailure").setBoolean(null, true);
            var type = loader.loadClass("net.shiroha233.roadweaver.structures.pieces.SimpleTemplatePiece");
            var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafe.setAccessible(true);
            var template = ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(type);
            var bounds = net.minecraft.world.level.levelgen.structure.StructurePiece.class.getDeclaredField("boundingBox");
            bounds.setAccessible(true);
            bounds.set(template, new net.minecraft.world.level.levelgen.structure.BoundingBox(1, 60, 2, 1, 64, 2));
            // 未提供真实世界，进入父类放置就会失败，必须在公开落块入口直接跳过可选模板。
            var place = Arrays.stream(type.getDeclaredMethods()).filter(method -> method.getName().equals("postProcess"))
                    .findFirst().orElseThrow();
            place.invoke(template, new Object[7]);
        }
    }

    /** 隔离加载真实道路和模板入口，只替换长城公开 API，避免修改进程中的守卫状态。 */
    private static URLClassLoader linkedGuard(Path folder) throws Exception {
        var source = folder.resolve("WallRoadApi.java");
        Files.writeString(source, """
                package local.plaincraft.greatwall.api;
                public final class WallRoadApi {
                    public static boolean pointFailure, rangeFailure, coarseFailure, entity, biome;
                    public static int solidMinX;
                    private static void point() { if (pointFailure) throw new IllegalStateException("点查询故障"); }
                    private static void range() { if (rangeFailure) throw new IllegalStateException("范围查询故障"); }
                    public static boolean blocks(int x, int y, int z) { point(); return entity && y == 70; }
                    public static boolean blocksWithin(int x, int y, int z, int radius) { return blocks(x, y, z); }
                    public static boolean biomeExcludesRoad(int x, int z) { point(); return biome && x == 8 && z == 9; }
                    public static boolean biomeExcludesRoad(int x, int z, int radius) { return biomeExcludesRoad(x, z); }
                    public static boolean biomeExcludesRoadBox(int x0, int z0, int x1, int z1) {
                        range(); return biome && x0 <= 8 && x1 >= 8 && z0 <= 9 && z1 >= 9;
                    }
                    public static boolean blocksVolume(int x0, int y0, int z0, int x1, int y1, int z1) {
                        range(); solidMinX = x0; return entity && y0 <= 70 && y1 >= 70;
                    }
                    public static boolean coarseMayAffect(int x, int z) {
                        if (coarseFailure) throw new IllegalStateException("粗筛故障"); return entity;
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-encoding", "UTF-8", "-d", folder.toString(), source.toString()));
        var urls = new java.net.URL[]{folder.toUri().toURL(), GreatWallRoadGuard.class.getProtectionDomain().getCodeSource().getLocation()};
        return new URLClassLoader(urls, GreatWallReadinessApiTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith(GreatWallRoadGuard.class.getName()) || name.startsWith(WallRoadAdapter.class.getName())
                        || name.equals("net.shiroha233.roadweaver.structures.pieces.SimpleTemplatePiece")
                        || name.equals("local.plaincraft.greatwall.api.WallRoadApi")) {
                    synchronized (getClassLoadingLock(name)) {
                        var loaded = findLoadedClass(name);
                        if (loaded == null) loaded = findClass(name);
                        if (resolve) resolveClass(loaded);
                        return loaded;
                    }
                }
                return super.loadClass(name, resolve);
            }
        };
    }

    private static boolean query(Class<?> guard, String method, int... coordinates) throws Exception {
        var parameters = Collections.nCopies(coordinates.length, int.class).toArray(Class<?>[]::new);
        try {
            return (boolean) guard.getMethod(method, parameters).invoke(null, Arrays.stream(coordinates).boxed().toArray());
        } catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof RuntimeException failure) throw failure;
            if (wrapped.getCause() instanceof Error failure) throw failure;
            throw wrapped;
        }
    }

    @Test
    void legacyTemplateQueryChecksExactColumnsAndHeights() {
        var checked = new java.util.ArrayList<String>();
        var queries = new WallRoadAdapter.TemplateQueries() {
            @Override public boolean biomeExcludesRoad(int x, int z) {
                return x == 8 && z == 9;
            }
            @Override public boolean coarseMayAffect(int x, int z) {
                return x == 1 && z == 2;
            }
            @Override public boolean blocks(int x, int y, int z) {
                checked.add(x + "," + y + "," + z);
                return x == 1 && y == 70 && z == 2;
            }
        };

        assertFalse(WallRoadAdapter.legacyTemplateOverlaps(1, 60, 1, 3, 64, 3, queries),
                "同区块粗筛命中不应跳过模板");
        assertFalse(WallRoadAdapter.legacyTemplateOverlaps(1, 60, 2, 1, 64, 2, queries),
                "保护列在模板高度之外不应跳过模板");
        assertTrue(WallRoadAdapter.legacyTemplateOverlaps(1, 68, 2, 1, 72, 2, queries),
                "实体列落在模板三维范围内时应跳过模板");
        assertTrue(WallRoadAdapter.legacyTemplateOverlaps(8, 60, 9, 8, 64, 9, queries),
                "长城群系保护整列，不受模板高度限制");
        assertEquals(13, checked.size(), "粗筛仅对命中的模板列逐高度复核");
    }

    @AfterEach
    void clearRegistry() {
        for (String id : GreatWallReadinessRegistry.providers()) {
            GreatWallReadinessRegistry.unregister(id);
        }
    }

    /** 最小测试提供者，各用例只覆盖所需行为。 */
    private record Fake(String ownerId, boolean ready, boolean throwOnReady,
                        boolean awaitReturn, String signature, boolean throwOnSignature)
            implements GreatWallReadiness {
        static Fake ready(String signature) {
            return new Fake("fake", true, false, true, signature, false);
        }

        static Fake notReady() {
            return new Fake("fake", false, false, false, null, false);
        }

        @Override
        public boolean isReady() {
            if (throwOnReady) throw new IllegalStateException("probe broke");
            return ready;
        }

        @Override
        public boolean awaitReady(long timeoutMillis) {
            if (throwOnReady) throw new IllegalStateException("probe broke");
            return awaitReturn;
        }

        @Override
        public String progressSignature() {
            if (throwOnSignature) throw new IllegalStateException("snapshot broke");
            return signature;
        }
    }

    @Test
    void unlinkedContractAnswersNotReady() {
        assertFalse(GreatWallReadinessApi.isLinked());
        assertFalse(GreatWallReadinessApi.isReady(), "no provider must never read as ready");
        assertFalse(GreatWallReadinessApi.isTerminalFailure());
        assertFalse(GreatWallReadinessApi.awaitReady(0L));
        assertFalse(GreatWallReadinessApi.awaitReady(50L));
        assertNull(GreatWallReadinessApi.progressSignature());
        assertTrue(GreatWallReadinessApi.describe().contains("linked=false"));
    }

    @Test
    void registeredProviderIsQueriedThroughTheContract() {
        GreatWallReadinessRegistry.register(Fake.ready("a|b|c"));
        assertTrue(GreatWallReadinessApi.isLinked());
        assertTrue(GreatWallReadinessApi.isReady());
        // 旧提供方只实现原契约：没有信号时保留旧的等待策略。
        assertFalse(GreatWallReadinessApi.isTerminalFailure());
        assertTrue(GreatWallReadinessApi.awaitReady(0L));
        assertTrue(GreatWallReadinessApi.awaitReady(10L));
        assertEquals("a|b|c", GreatWallReadinessApi.progressSignature());
    }

    @Test
    void throwingProbeFailsClosedNeverOpen() {
        GreatWallReadinessRegistry.register(new Fake("broken", true, true, true, "x", true));
        // 提供者字段声称就绪时，探测抛错仍应返回未就绪。
        assertFalse(GreatWallReadinessApi.isReady());
        assertFalse(GreatWallReadinessApi.awaitReady(10L));
        assertNull(GreatWallReadinessApi.progressSignature(),
                "a broken snapshot must read as 'no signal', never as a constant");
    }

    @Test
    void brokenTerminalProbeDoesNotInventAnExplicitFailure() {
        GreatWallReadinessRegistry.register(new GreatWallReadiness() {
            @Override public String ownerId() { return "broken-terminal"; }
            @Override public boolean isReady() { return false; }
            @Override public boolean awaitReady(long timeoutMillis) { return false; }
            @Override public String progressSignature() { return null; }
            @Override public boolean isTerminalFailure() { throw new LinkageError("探针不可用"); }
        });
        // 探针坏了只能继续保守等待，不能替上游宣告失败或成功。
        assertFalse(GreatWallReadinessApi.isTerminalFailure());
        assertFalse(GreatWallReadinessApi.isReady());
    }

    @Test
    void notReadyProviderHoldsTheGate() {
        GreatWallReadinessRegistry.register(Fake.notReady());
        assertTrue(GreatWallReadinessApi.isLinked());
        assertFalse(GreatWallReadinessApi.isReady());
        assertFalse(GreatWallReadinessApi.awaitReady(10L));
    }

    @Test
    void nonPositiveTimeoutDoesNotBlock() {
        // 非正等待时限只执行即时查询。

        GreatWallReadinessRegistry.register(new Fake("fake", true, false, false, null, false));
        assertTrue(GreatWallReadinessApi.awaitReady(0L), "0 means query, not wait");
        assertFalse(GreatWallReadinessApi.awaitReady(10L), "positive timeout uses the blocking form");
    }

    @Test
    void blankOwnerIdIsRejected() {
        boolean threw = false;
        try {
            GreatWallReadinessRegistry.register(new Fake("  ", true, false, true, null, false));
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue(threw, "a provider without an id cannot be identified in diagnostics");
    }
}
