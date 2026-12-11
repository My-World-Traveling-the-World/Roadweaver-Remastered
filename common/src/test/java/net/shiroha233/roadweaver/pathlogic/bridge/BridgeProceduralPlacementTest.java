/* 文件职责：通过程序桥实际施工入口验证水下灯距和净空使用同一配置快照。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.util.Line;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class BridgeProceduralPlacementTest {
    @BeforeAll
    static void initializeRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest
    @CsvSource({"0,4,true", "4,0,false"})
    void underwaterLightsFollowTheConstructionSnapshot(int globalInterval, int capturedInterval, boolean lit) {
        var global = ConfigService.get().bridge();
        int saved = global.lightIntervalBlocks();
        try {
            var config = ConfigService.get().snapshot();
            config.bridge().setLightIntervalBlocks(capturedInterval);
            config.bridge().setClearHeight(6);
            global.setLightIntervalBlocks(globalInterval);

            var middle = new BlockPos(4, 64, 8);
            var station = new RoadSegmentPlacement(middle, List.of(middle));
            var road = new RoadData(3, 0, List.of(), List.of(), List.of(station), List.of(), List.of(64), 1, 2);
            var context = BridgeSegmentPlanner.newContext(new ChunkPos(middle), List.of(station), null,
                    1, i -> 0, true, (column, deckY) -> true);
            var line = new Line(new Vec3(0, 64, 8), new Vec3(24, 64, 8));
            var site = new BridgePlacementWorld(middle);
            assertTrue(BridgeSegmentPlanner.processSegment(site.world(), road, station, middle,
                    middle.west(), middle.east(), road.width(), 64, 0, RandomSource.create(1), config,
                    List.of(), 0, context, line));

            var lights = site.writes.entrySet().stream().filter(entry -> entry.getValue().is(Blocks.LANTERN))
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            BlockPos lamp = middle.atY(70);
            assertEquals(lit ? Set.of(lamp) : Set.of(), lights,
                    "菜单中的灯距变化只能影响后续施工快照");
            assertTrue(site.writes.containsKey(middle.below()), "关闭灯光仍需实际施工甲板");
            assertTrue(site.writes.get(lamp.above()).is(Blocks.LIGHT_BLUE_STAINED_GLASS)
                    || site.writes.get(lamp.above()).is(Blocks.CYAN_STAINED_GLASS)
                    || site.writes.get(lamp.above()).is(Blocks.BLUE_STAINED_GLASS));
            if (lit) assertTrue(site.writes.get(lamp).getValue(LanternBlock.HANGING));
        } finally {
            global.setLightIntervalBlocks(saved);
        }
    }

}
