/* 文件职责：验证完整可能群系预筛保留地下、高空及模组候选。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StructureBiomeEligibilityTest {
    @Test void undergroundAndHighAltitudeBiomesMustSurviveSurfaceProbeDisagreement() {
        var complete = Set.of("minecraft:plains", "pack:deep_cave", "pack:sky_grove");
        assertTrue(PreparedStartResolver.hasAnyPossibleBiome(complete, List.of("pack:deep_cave")));
        assertTrue(PreparedStartResolver.hasAnyPossibleBiome(complete, List.of("pack:sky_grove")));
        assertTrue(PreparedStartResolver.hasAnyPossibleBiome(complete,
                List.of("minecraft:nether_wastes", "pack:deep_cave")));
    }

    @Test void onlyProvablyDisjointOrEmptyAllowedSetsCanSkipNativeGeneration() {
        var complete = Set.of("minecraft:plains", "pack:ocean_ridge");
        assertFalse(PreparedStartResolver.hasAnyPossibleBiome(complete, List.of("minecraft:nether_wastes")));
        assertFalse(PreparedStartResolver.hasAnyPossibleBiome(complete, List.of()));
        assertTrue(PreparedStartResolver.hasAnyPossibleBiome(complete, List.of("pack:ocean_ridge")),
                "名称包含 ocean 不能替代生成器完整集合");
    }
}
