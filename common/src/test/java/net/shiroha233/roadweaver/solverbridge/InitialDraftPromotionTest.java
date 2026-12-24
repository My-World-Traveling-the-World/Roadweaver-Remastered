package net.shiroha233.roadweaver.solverbridge;

import static org.junit.jupiter.api.Assertions.*;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.pathlogic.structures.OwnedStructureBox;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 复核完成后升级整稿，同时验证变化输入、失败和中断不会恢复过期结果。 */
final class InitialDraftPromotionTest {
    private static final BlockPos START = new BlockPos(32, 64, 64);
    private static final BlockPos END = new BlockPos(160, 64, 64);
    private static final List<BlockPos> ROUTE = List.of(START, START.offset(64, 2, 0), END);

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void aCompletedReplayBecomesAWholeDraftForTheNextWave() {
        var run = new Run();
        run.incomplete = true;
        assertEquals(ROUTE, run.find(false));
        run.incomplete = false;
        assertEquals(ROUTE, run.find(true));
        run.restoredProfile.set(0);
        assertEquals(ROUTE, run.find(true));
        assertEquals(2, run.searches.get(), "完成比较后的第三波应恢复整稿");
        assertEquals(2, run.restoredProfile.get(), "恢复第二波真正完成的纵坡元数据");
        assertEquals(1, run.memo.draftHits());
    }

    @Test void aReplayWithoutACaptureCanStillPublishItsCompletedDraft() {
        var run = new Run();
        assertEquals(ROUTE, run.find(true));
        assertEquals(ROUTE, run.find(true));
        assertEquals(1, run.searches.get());
        assertEquals(1, run.memo.draftHits());
    }

    @Test void changedInputsAreRecomputedOnceAndThenBecomeTheNewDraft() {
        for (int change = 0; change < 5; change++) {
            var run = new Run();
            run.find(false);
            switch (change) {
                case 0 -> run.water++;
                case 1 -> run.trees++;
                case 2 -> run.config = "step4";
                case 3 -> run.terrain = terrain(65);
                case 4 -> run.protection = protection(true);
                default -> throw new AssertionError(change);
            }
            assertEquals(ROUTE, run.find(true));
            assertEquals(ROUTE, run.find(true));
            assertEquals(2, run.searches.get(), "输入变化种类 " + change);
            assertEquals(1, run.memo.draftHits());
        }
    }

    @Test void changedInputsAndAFailedSearchCannotResurrectAnEarlierDraft() {
        var run = new Run();
        run.find(false);
        run.water++;
        run.path = null;
        assertNull(run.find(true));
        run.water--;
        run.path = ROUTE;
        assertEquals(ROUTE, run.find(true));
        assertEquals(3, run.searches.get(), "新一轮失败后不能捞回旧输入的整稿");
        assertEquals(0, run.memo.draftHits());
    }

    @Test void incompleteReplaysContinueComparingCandidates() {
        var run = new Run();
        run.incomplete = true;
        for (boolean replay : new boolean[]{false, true, true}) run.find(replay);
        assertEquals(3, run.searches.get());
        assertEquals(0, run.memo.draftHits());
    }

    @Test void unstableInputsAreNeverPublishedByAReplay() {
        var run = new Run();
        run.stable = false;
        run.find(true);
        run.find(true);
        run.stable = true;
        run.find(true);
        run.find(true);
        assertEquals(3, run.searches.get());
        assertEquals(1, run.memo.draftHits());
    }

    @Test void interruptedReplayRestorationStillPropagatesCancellation() {
        var run = new Run();
        run.find(true);
        try {
            Thread.currentThread().interrupt();
            assertThrows(RuntimeException.class, () -> run.find(true));
            assertEquals(1, run.searches.get());
        } finally {
            Thread.interrupted();
        }
    }

    private static final class Run {
        final InitialBandSolveReuse memo = new InitialBandSolveReuse();
        final AtomicInteger searches = new AtomicInteger();
        final AtomicInteger restoredProfile = new AtomicInteger();
        CoarseTerrainRegion terrain = terrain(64);
        PlanningSnapshot protection = protection(false);
        String config = "step8";
        long trees = 1;
        int water = 1;
        boolean incomplete;
        boolean stable = true;
        List<BlockPos> path = ROUTE;

        List<BlockPos> find(boolean replay) {
            return memo.inPass(replay, terrain, terrain.solveTerrain(), config, () ->
                    InitialBandSolveReuse.wholeDraft(START, END, protection, trees, () -> {
                        restoredProfile.set(searches.incrementAndGet());
                        if (incomplete) {
                            InitialBandSolveReuse.landing(
                                    new InitialBandSolveReuse.Landing(START, END, false, false),
                                    () -> ROUTE, () -> () -> {});
                            InitialBandSolveReuse.skipDraftCapture();
                        }
                        return path;
                    }, () -> {
                        int value = restoredProfile.get();
                        return () -> restoredProfile.set(value);
                    }, new InitialBandSolveReuse.DraftWater<>(() -> water, Integer.class, saved -> saved == water),
                            () -> stable));
        }
    }

    private static PlanningSnapshot protection(boolean blocked) {
        Set<OwnedStructureBox> boxes = blocked ? Set.of(new OwnedStructureBox(null,
                new BoundingBox(80, 60, 60, 112, 70, 68), null)) : Set.of();
        return new PlanningSnapshot(boxes, Map.of(), Set.of(), Set.of(), Set.of(), LongSet.of(1), 3);
    }

    private static CoarseTerrainRegion terrain(int height) {
        var dimension = ResourceLocation.withDefaultNamespace("overworld");
        var key = CoarseTerrainTileKey.forBlock(dimension, 0, 0, 8, 32);
        short[] heights = new short[key.sampleWidth() * key.sampleHeight()];
        Arrays.fill(heights, (short) height);
        var tile = new CoarseTerrainTile(key, 63, key.sampleWidth(), key.sampleHeight(),
                heights, heights.clone(), new byte[heights.length]);
        return new CoarseTerrainRegion(CoarseRegionBounds.aligned(dimension, 0, 0, 248, 248, 8),
                63, Map.of(key, tile));
    }
}
