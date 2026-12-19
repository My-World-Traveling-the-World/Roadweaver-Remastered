package net.shiroha233.roadweaver.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.shiroha233.roadweaver.api.incoming.GreatWallReadinessApi;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadiness;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadinessRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 覆盖长城就绪API的成功、故障和等待状态。 */
class GreatWallReadinessApiTest {

    @Test
    void wallQueryFailureProtectsTheSiteButPreservesCancellationAndFatalErrors() {
        try {
            assertTrue(GreatWallRoadGuard.protectOnFailure(new IllegalStateException("占地暂不可读")));
            var cancelled = new java.util.concurrent.CancellationException();
            assertSame(cancelled, assertThrows(java.util.concurrent.CancellationException.class,
                    () -> GreatWallRoadGuard.protectOnFailure(new java.util.concurrent.CompletionException(cancelled))));
            var fatal = new AssertionError("查询失败");
            assertSame(fatal, assertThrows(AssertionError.class, () -> GreatWallRoadGuard.protectOnFailure(fatal)));
        } finally {
            GreatWallRoadGuard.resetDiagnostics();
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
