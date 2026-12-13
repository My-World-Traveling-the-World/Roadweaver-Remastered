/* 文件职责：按堡垒村西路存档断面回放岩浆下穿、洞身施工及路面铺设。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.core.LoadedFluidRoadRepair;
import net.shiroha233.roadweaver.pathlogic.pathcalc.SavedDetourProfile;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.ValidationResult;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.Collision;

import static org.junit.jupiter.api.Assertions.*;

/** 全线从同一份原始方块重算接坡、绕行和下穿，禁止预先补铺。 */
final class SavedWestTunnelReplay {
    private SavedWestTunnelReplay() {}

    static void rebuild(RoadData original, WorldGenLevel world) {
        // 离线引导缺少水标签；还原水和流动水，避免把含水方块误判成岩浆。
        var tags = BuiltInRegistries.FLUID.getTags().collect(java.util.stream.Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        tags.putIfAbsent(FluidTags.WATER, List.of());
        var waterTags = new HashMap<>(tags);
        waterTags.put(FluidTags.WATER, List.of(BuiltInRegistries.FLUID.wrapAsHolder(Fluids.WATER),
                BuiltInRegistries.FLUID.wrapAsHolder(Fluids.FLOWING_WATER)));
        try {
            BuiltInRegistries.FLUID.bindTags(waterTags);
            rebuildUnderpass(original, world);
        } finally {
            BuiltInRegistries.FLUID.bindTags(tags);
        }
    }

    private static void rebuildUnderpass(RoadData original, WorldGenLevel world) {
        var hits = collisions(original, world);
        System.out.printf("VILLAGE westHits=%s%n", hits.stream()
                .map(hit -> hit.segmentIndex() + "@" + hit.position().toShortString()).toList());
        assertEquals(29, hits.size());
        // 历史存档只提供实际方块；本轮不推断生成时的结构快照。改高后逐站执行真实施工预检。
        var road = LoadedFluidRoadRepair.planBypass(original, hits, world.getMinBuildHeight(), candidate -> {
            var conflicts = collisions(candidate, world);
            return conflicts.isEmpty() ? ValidationResult.success()
                    : new ValidationResult(false, RoadFluidClearance.REFUSAL, conflicts.getFirst());
        }, candidate -> collisions(candidate, world), (base, shifted) -> SavedDetourProfile.fit(base, shifted, world),
                candidate -> ConstructionSpanMasks.of(candidate, 4).protectedGapCount() == 0);
        assertNotSame(original, road, "西线未得到可施工下穿候选");
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var masks = ConstructionSpanMasks.of(road, 4);
        assertTrue(collisions(road, world).isEmpty());
        assertEquals(original.targetY().subList(295, 305), road.targetY().subList(295, 305));
        assertEquals(original.roadSegmentList().subList(295, 305), road.roadSegmentList().subList(295, 305));
        for (int station : List.of(413, 424, 465)) {
            assertTrue(masks.tunnelAt(station));
            assertTrue(road.targetY().get(station) < original.targetY().get(station));
        }
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        reportGrade(original.targetY(), road.targetY());
        TunnelStationRoles.prepare(null, road,
                (x, z, roof) -> world.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) <= roof);
        int paved = 0;
        for (int i = 0; i < heights.length; i++) {
            if (heights[i] == original.targetY().get(i)
                    && road.roadSegmentList().get(i).equals(original.roadSegmentList().get(i))) continue;
            if (masks.tunnelAt(i)) construct(road, centers, heights, world, i);
            else pave(road, centers, heights, world, i, false, false);
            paved++;
        }
        // 走廊步行允许绕行；另验下穿段的每一列实际路面，避免从洞外绕过断口而通过。
        int checked = 0;
        for (int i = 413; i <= 466; i++) {
            if (i > 424 && i < 464) continue;
            var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(i), i, centers, heights, i);
            for (var pos : section.road()) {
                var floor = pos.below();
                assertTrue(world.getBlockState(floor).isCollisionShapeFullBlock(world, floor), floor.toString());
                for (var cell : List.of(pos, pos.above())) {
                    assertTrue(world.getBlockState(cell).getCollisionShape(world, cell).isEmpty(), cell.toString());
                    assertTrue(world.getFluidState(cell).isEmpty(), cell.toString());
                }
                checked++;
            }
        }
        System.out.printf("VILLAGE westDryColumns=%d paved=%d hazards=%d remaining=0%n", checked, paved, hits.size());
    }

    /** 变化窗口连同两端未改高的接点一起统计，避免漏掉接坡产生的反向起伏。 */
    private static void reportGrade(List<Integer> before, List<Integer> after) {
        int first = before.size(), last = -1, changed = 0;
        for (int i = 0; i < before.size(); i++) {
            if (before.get(i).equals(after.get(i))) continue;
            first = Math.min(first, i);
            last = i;
            changed++;
        }
        assertTrue(first > 0 && last < after.size() - 1 && changed > 0, "联合规划应保持两端接点");
        int oldRise = 0, newRise = 0;
        for (int i = first; i <= last + 1; i++) {
            oldRise += Math.abs(before.get(i) - before.get(i - 1));
            int step = Math.abs(after.get(i) - after.get(i - 1));
            assertTrue(step <= 1, "接坡跳阶 " + i);
            newRise += step;
        }
        System.out.printf("VILLAGE westGrade range=%d..%d changed=%d oldRise=%d newRise=%d%n",
                first, last, changed, oldRise, newRise);
        assertTrue(newRise <= oldRise, "下穿不应增加累计起伏");
    }

    /** 全幅洞身含两侧衬墙，每站取与施工体积相交的最低岩浆。 */
    private static List<Collision> collisions(RoadData road, WorldGenLevel world) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, 0);
        var hits = new ArrayList<Collision>();
        var config = new ModConfig();
        for (int i = 0; i < profile.length; i++) {
            var segment = road.roadSegmentList().get(i);
            var section = PlannedSectionBuilder.plannedSection(segment, i, centers, profile, i);
            boolean tunnel = masks.tunnelAt(i);
            BlockPos first = null;
            for (var column : section.road()) {
                var hit = RoadFluidClearance.firstHazard(world, column,
                        tunnel ? config.tunnelClearHeight() : config.roadClearHeight());
                if (hit != null && (first == null || hit.getY() < first.getY())) first = hit;
            }
            if (tunnel) {
                for (var column : section.shell()) {
                    for (int dy = 0; dy <= RoadTunnelBuilder.roofOffset(); dy++) {
                        var pos = column.above(dy);
                        if (world.getBlockState(pos).is(Blocks.LAVA) && (first == null || pos.getY() < first.getY())) first = pos;
                    }
                }
            }
            if (first != null) hits.add(new Collision(i, first, profile[i], Integer.MIN_VALUE, Integer.MIN_VALUE,
                    tunnel ? SpanType.TUNNEL : null, tunnel ? "loaded_tunnel_shell_fluid" : "loaded_non_water_fluid"));
        }
        return hits;
    }

    /** 与区块施工同序，先预检、再铺路、最后开挖和封顶。 */
    private static void construct(RoadData road, List<BlockPos> centers, int[] profile, WorldGenLevel world, int i) {
        var segment = road.roadSegmentList().get(i);
        RoadTunnelBuilder.processSegment(world, road, segment, i, centers, profile, plan -> {
            assertTrue(plan.active(), "隧道第 " + i + " 站拒建 " + plan.refusalReason());
            pave(road, centers, profile, world, i, plan.portal(), true);
            RoadTunnelBuilder.apply(world, plan);
        });
    }

    private static void pave(RoadData road, List<BlockPos> centers, int[] profile, WorldGenLevel world,
                             int i, boolean portal, boolean tunnel) {
        var segment = road.roadSegmentList().get(i);
        var grade = SegmentPaver.planGrade(world, segment, i, centers, profile, tunnel);
        var refusals = new HashMap<Integer, String>();
        boolean paved = SegmentPaver.paveSegment(world, new SegmentPaver.PaveRequest(road, segment, i, centers,
                profile, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                RandomSource.create(8), new ModConfig(), refusals, portal, tunnel, null));
        assertTrue(paved && refusals.isEmpty(), "铺路第 " + i + " 站拒建 " + refusals);
    }
}
