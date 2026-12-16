/* 文件职责：验证生产与历史回放共用山路改线禁区、实体点和跨边筛选。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MountainDetourCandidateFilterTest {
    private static final List<BlockPos> ORIGINAL = List.of(
            new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
            new BlockPos(3, 64, 0), new BlockPos(4, 64, 0));

    @Test
    void fiveBlockRoadChecksActualColumnsInsteadOfAThreeBlockSquare() {
        var centers = java.util.stream.IntStream.rangeClosed(0, 12)
                .mapToObj(z -> new BlockPos(1953, 215, -883 + z)).toList();
        var sections = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var config = config(CorridorBan.NONE);
        assertTrue(MountainDetourCandidateFilter.allowsFootprintChange(config, sections,
                column -> column.getX() <= 1950, (from, to) -> false),
                "真实1056塔边距中心三格，实际五格铺面应仍能从旁通过");
        assertFalse(MountainDetourCandidateFilter.allowsFootprintChange(config, sections,
                column -> column.getX() == 1951 && column.getY() == 215, (from, to) -> false),
                "实体进入真实路肩时仍须拒绝");
        assertFalse(MountainDetourCandidateFilter.allowsFootprintChange(config, sections,
                column -> false, (from, to) -> from.getZ() == -880 && to.getZ() == -879));
        var village = config(CorridorBan.villageBoxes(
                new BoundingBox(1953, 0, -877, 1953, 300, -877), null));
        assertFalse(MountainDetourCandidateFilter.allowsFootprintChange(village, sections,
                column -> false, (from, to) -> false));
    }

    @Test
    void routeAndVillageCorridorsUseTheirOwnPathSections() {
        var route = config(CorridorBan.villageBoxes(new BoundingBox(1, 0, 0, 1, 100, 0), null));
        var village = config(CorridorBan.villageBoxes(new BoundingBox(4, 0, 0, 4, 100, 0), null));
        var changed = ORIGINAL.subList(3, 5);
        assertFalse(MountainDetourCandidateFilter.allowsRoute(route, ORIGINAL));
        assertTrue(MountainDetourCandidateFilter.allowsChange(route, changed, pos -> false, (from, to) -> false),
                "村界在未改动段内时允许保留原线");
        assertFalse(MountainDetourCandidateFilter.allowsChange(village, changed, pos -> false, (from, to) -> false),
                "改动段不能穿过村界");
    }

    @Test
    void changedStationsAndTheirConnectingEdgesUseInjectedWorldObstacles() {
        var village = config(CorridorBan.NONE);
        var changed = ORIGINAL.subList(2, 5);
        assertFalse(MountainDetourCandidateFilter.allowsChange(village, changed,
                pos -> pos.equals(ORIGINAL.getLast()), (from, to) -> false));
        assertFalse(MountainDetourCandidateFilter.allowsChange(village, changed, pos -> false,
                (from, to) -> from.equals(ORIGINAL.get(3)) && to.equals(ORIGINAL.get(4))));
    }

    private static PathfindingCostConfig config(CorridorBan ban) {
        var config = new PathfindingCostConfig();
        config.setCorridorBan(ban);
        return config;
    }
}
