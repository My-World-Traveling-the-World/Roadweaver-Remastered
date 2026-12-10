/* 文件职责：验证隧道预检传播取消与缺列，并检查薄覆土后的实际危险方块。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TunnelPreflightTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void shallowCoverDoesNotHideLavaInTheFollowingColumn() {
        var a = new BlockPos(0, 64, 0);
        var b = a.east();
        var section = new PlannedSection(List.of(), List.of(a, b), List.of(), List.of(a, b), a);
        var road = new RoadData(1, 0, List.of(), List.of(), List.of(), List.of(), List.of(), 1, 2);
        var check = RoadTunnelBuilder.sectionSafe(world(b.above(), 320), road, section, new SpanState(), false);
        assertFalse(check.safe());
        assertEquals("fluid-in-volume", check.reason());
        assertEquals(b.above(), check.position());
    }

    @Test
    void worldHeightOverflowIsRejectedByEveryRole() {
        var column = new BlockPos(0, 318, 0);
        var section = new PlannedSection(List.of(), List.of(column), List.of(), List.of(column), column);
        var world = world(null, 320);
        assertEquals("invalid-section-height", RoadTunnelBuilder.sectionSafe(world, null, section, null, false).reason());
        assertEquals("invalid-portal-height", PortalSafetyRules.portalSafe(world, null, section, null).reason());
        assertEquals("invalid-junction-height", PortalSafetyRules.junctionSafe(world, null, section, null, false).reason());
    }

    @Test
    void junctionChecksTheTopLayerItWillActuallyExcavate() {
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.roadAppearance().setTunnelClearHeight(2);
        var settings = TunnelBuildSettings.from(config);
        var column = new BlockPos(0, 64, 0);
        for (boolean roadColumn : List.of(false, true)) {
            var section = new PlannedSection(roadColumn ? List.of(column) : List.of(),
                    List.of(column), List.of(), List.of(column), column);
            var lava = column.above(3);
            var check = PortalSafetyRules.junctionSafe(world(lava, 320), null, section,
                    new SpanState(), false, settings);
            assertFalse(check.safe(), "洞内路口会清掉净空上方一层，预检须覆盖该层");
            assertEquals("fluid-in-junction", check.reason());
            assertEquals(lava, check.position());
            assertTrue(PortalSafetyRules.junctionSafe(world(lava.above(), 320), null, section,
                    new SpanState(), false, settings).safe(), "开挖体积外的流体不属于本次预检");
        }
    }

    private static WorldGenLevel world(BlockPos lava, int maxY) {
        var biome = net.minecraft.core.Holder.direct(new net.minecraft.world.level.biome.Biome.BiomeBuilder()
                .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
                .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder()
                        .fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
                .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY).build());
        return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getLevel" -> null;
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> maxY;
                    case "getHeight" -> 65;
                    case "getSeaLevel" -> 63;
                    case "getBiome" -> biome;
                    case "getBlockState" -> args[0].equals(lava) ? Blocks.LAVA.defaultBlockState()
                            : ((BlockPos) args[0]).getY() <= 64 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
                    case "hasChunk" -> true;
                    default -> throw new AssertionError("未声明的预检世界读取 " + method.getName());
                });
    }

    @Test
    void allSectionRolesPropagateUnavailableColumnsAndCancellation() {
        var column = new BlockPos(0, 64, 0);
        var section = new PlannedSection(List.of(), List.of(column), List.of(), List.of(column), column);
        for (RuntimeException failure : List.of(new RoadChunkPlan.Deferred(), new CancellationException("取消施工"))) {
            var world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> { throw failure; });
            assertSame(failure, assertThrows(failure.getClass(),
                    () -> RoadTunnelBuilder.sectionSafe(world, null, section, null, false)));
            assertSame(failure, assertThrows(failure.getClass(),
                    () -> PortalSafetyRules.portalSafe(world, null, section, null)));
            assertSame(failure, assertThrows(failure.getClass(),
                    () -> PortalSafetyRules.junctionSafe(world, null, section, null, false)));
        }
    }
}
