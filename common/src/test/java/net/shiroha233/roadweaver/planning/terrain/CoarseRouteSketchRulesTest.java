/* 文件职责：验证粗略道路草图按地面、坡度和跨越规则分组后的桥涵高程。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.Arrays;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

final class CoarseRouteSketchRulesTest {
    @Test
    void longWaterUsesConfiguredBridgeClearanceAndShallowCrossingClearance() {
        var path = IntStream.range(0, 20).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        int[] ground = new int[path.size()];
        int[] tunnel = new int[path.size()];
        int[] water = new int[path.size()];
        int[] depth = new int[path.size()];
        Arrays.fill(ground, 64);
        Arrays.fill(tunnel, 64);
        Arrays.fill(water, 65);
        Arrays.fill(depth, 1);

        var groundRules = new CoarseRouteSketch.GroundRules(5, 4, 8, 6);
        var gradeRules = new CoarseRouteSketch.GradeRules(0.5, false, null);
        var bridgeRules = new CoarseRouteSketch.Rules(groundRules, gradeRules,
                new CoarseRouteSketch.CrossingRules(4, 2, 2, 4));
        var bridge = CoarseRouteSketch.build(path, ground, tunnel, water, depth, bridgeRules);
        assertEquals(CoarseRouteSketch.BRIDGE, bridge.modes()[8]);
        assertEquals(69, bridge.heights()[8]);

        var culvertRules = new CoarseRouteSketch.Rules(groundRules, gradeRules,
                new CoarseRouteSketch.CrossingRules(40, 30, 2, 4));
        var culvert = CoarseRouteSketch.build(path, ground, tunnel, water, depth, culvertRules);
        assertEquals(CoarseRouteSketch.CULVERT, culvert.modes()[8]);
        assertEquals(67, culvert.heights()[8]);
    }
}
