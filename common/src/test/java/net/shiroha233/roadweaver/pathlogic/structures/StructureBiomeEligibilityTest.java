/* 文件职责：验证完整可能群系预筛保留地下、高空及模组候选。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import java.util.Set;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StructureBiomeEligibilityTest {
    @Test void undergroundAndHighAltitudeBiomesMustSurviveSurfaceProbeDisagreement() {
        var complete = Set.of("minecraft:plains", "pack:deep_cave", "pack:sky_grove");
        assertTrue(eligible(complete, List.of("pack:deep_cave")));
        assertTrue(eligible(complete, List.of("pack:sky_grove")));
        assertTrue(eligible(complete,
                List.of("minecraft:nether_wastes", "pack:deep_cave")));
    }

    @Test void onlyProvablyDisjointOrEmptyAllowedSetsCanSkipNativeGeneration() {
        var complete = Set.of("minecraft:plains", "pack:ocean_ridge");
        assertFalse(eligible(complete, List.of("minecraft:nether_wastes")));
        assertFalse(eligible(complete, List.of()));
        assertTrue(eligible(complete, List.of("pack:ocean_ridge")),
                "名称包含 ocean 不能替代生成器完整集合");
    }

    @Test void repeatedAllowedBiomeUsesACurrentWitnessInsteadOfRepeatingTheWholeScan() {
        var cache = new BiomeIntersectionCache<String>(2);
        var allowed = new LinkedHashSet<String>();
        for (int i = 0; i < 128; i++) allowed.add("elsewhere:" + i);
        allowed.add("pack:deep_cave");
        var possible = Set.of("minecraft:plains", "pack:deep_cave");
        for (int request = 0; request < 20_010; request++)
            assertTrue(cache.intersects(possible, allowed, allowed::contains));
        assertEquals(20_009, cache.stats().hits());
        assertEquals(1, cache.stats().scans());
        assertEquals(129, cache.stats().visited(), "这里只量测群系遍历次数，不能视为整轮预热倍数");
    }

    @Test void allowedTagRebindAndGeneratorChangesCannotLeaveAStaleDecision() {
        var cache = new BiomeIntersectionCache<String>(2);
        var allowed = new HashSet<>(Set.of("pack:cave", "pack:sky"));
        assertTrue(cache.intersects(Set.of("pack:cave"), allowed, allowed::contains));
        allowed.remove("pack:cave");
        assertFalse(cache.intersects(Set.of("pack:cave"), allowed, allowed::contains));
        allowed.add("pack:cave");
        assertTrue(cache.intersects(Set.of("pack:cave"), allowed, allowed::contains),
                "无交集不得缓存成永久拒绝");
        assertTrue(cache.intersects(Set.of("pack:sky"), allowed, allowed::contains),
                "换生成器后必须改用仍可能生成的群系");
        assertFalse(cache.intersects(Set.of("minecraft:nether_wastes"), allowed, allowed::contains));
    }

    @Test void capacityNeverTurnsAValidStructureIntoARejectedCandidateAndClearReleasesIt() {
        var cache = new BiomeIntersectionCache<String>(1);
        var cave = List.of("pack:cave");
        var sky = List.of("pack:sky");
        var possible = Set.of("pack:cave", "pack:sky");
        assertTrue(cache.intersects(possible, cave, cave::contains));
        for (int request = 0; request < 10; request++)
            assertTrue(cache.intersects(possible, sky, sky::contains));
        assertEquals(1, cache.stats().retained());
        assertTrue(cache.intersects(possible, cave, cave::contains));
        assertEquals(1, cache.stats().hits());
        cache.clear();
        assertEquals(new BiomeIntersectionCache.Stats(0, 0, 0, 0), cache.stats());
    }

    @Test void concurrentPredictionsAgreeWithCompleteIntersection() throws Exception {
        var cache = new BiomeIntersectionCache<String>(16);
        var sets = List.of(List.of("pack:cave"), List.of("pack:sky"), List.of("minecraft:nether_wastes"),
                List.of("pack:cave", "pack:sky"), List.<String>of());
        try (var pool = Executors.newFixedThreadPool(4)) {
            var work = new ArrayList<Callable<Boolean>>();
            for (int request = 0; request < 256; request++) {
                var allowed = sets.get(request % sets.size());
                var possible = request % 2 == 0 ? Set.of("pack:cave") : Set.of("pack:sky");
                work.add(() -> cache.intersects(possible, allowed, allowed::contains)
                        == !java.util.Collections.disjoint(possible, allowed));
            }
            for (var result : pool.invokeAll(work)) assertTrue(result.get());
        }
        assertTrue(cache.stats().retained() <= 16);
    }

    private static boolean eligible(Set<String> possible, List<String> allowed) {
        return new BiomeIntersectionCache<String>(1).intersects(possible, allowed, allowed::contains);
    }
}
