/* 文件职责：直接验证缺样回落及世界读边界，防止拆分后重新读取未加载区块。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TargetTerrainInputsTest {
    @Test
    void reusedBuffersRespectChangingWidthsAndShorterEndWindows() {
        var centers = List.of(p(0), p(10), p(20), p(30), p(40));
        var heights = new int[]{64, 92, 80, 61, 73};
        var segments = new ArrayList<RoadSegmentPlacement>();
        var samples = new HashMap<Long, AccurateHeightSample>();
        int[] widths = {4, 4, 1, 0, 3};
        for (int i = 0; i < centers.size(); i++) {
            var columns = new ArrayList<BlockPos>();
            samples.put(key(i * 10), sample(heights[i]));
            for (int j = 0; j < widths[i]; j++) {
                columns.add(p(i * 10 + j));
                samples.put(key(i * 10 + j), sample(heights[i] - j));
            }
            segments.add(new RoadSegmentPlacement(centers.get(i), columns));
        }
        var result = TargetTerrainInputs.sample(segments, centers, 2, ignored -> samples,
                AccurateHeightSample::worldSurfaceWg, ignored -> 99);
        assertArrayEquals(heights, result.terrainY());
        assertArrayEquals(new int[]{62, 90, 80, 61, 71}, result.footprintSupport());
        assertArrayEquals(new int[]{80, 72, 73, 77, 73}, result.base());
    }

    @Test void linearFootprintSupportMatchesFrozenSortIncludingDuplicatesAndLimits(){
        var random=new Random(20261125);
        for(int width:new int[]{0,1,2,3,4,5,12,64,257})for(int iteration=0;iteration<100;iteration++){
            var values=new int[width];for(int i=0;i<width;i++)values[i]=switch(random.nextInt(6)){
                case 0->Integer.MIN_VALUE;case 1->Integer.MAX_VALUE;default->random.nextInt(17)-8;};
            var saved=values.clone();var sorted=values.clone();Arrays.sort(sorted);
            int expected=width==0?0:sorted[width>=4?1:0];
            assertEquals(expected,net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner.robustFootprintSupport(values));
            assertArrayEquals(saved,values,"求支撑高度不能改动调用方站列");
        }
        assertEquals(0,net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner.robustFootprintSupport(null));
    }
    @Test
    void completeBatchIncludesCentersAndNeverReadsWorld() {
        var centers = List.of(p(-2), p(0), p(2));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        AtomicInteger calls = new AtomicInteger();
        var input = TargetTerrainInputs.sample(segments, centers, 1, positions -> {
            calls.incrementAndGet();
            assertEquals(List.of(p(-2), p(0), p(2), p(-2), p(0), p(2)), positions);
            return Map.of(key(-2), sample(60), key(0), sample(80), key(2), sample(70));
        }, AccurateHeightSample::worldSurfaceWg, p -> { throw new AssertionError("unexpected world read"); });
        assertEquals(1, calls.get());
        assertArrayEquals(new int[]{60, 80, 70}, input.terrainY());
        assertArrayEquals(new int[]{60, 80, 70}, input.footprintSupport());
        assertArrayEquals(new int[]{70, 70, 75}, input.base());
        assertEquals(3, input.footprintSamples().size());
    }

    @Test
    void missingCenterUsesWidthSupportAndMissingWidthUsesSampledCenter() {
        var segments = List.of(new RoadSegmentPlacement(p(0), List.of(p(-1), p(1))),
                new RoadSegmentPlacement(p(4), List.of(p(3), p(5))));
        List<BlockPos> reads = new ArrayList<>();
        var input = TargetTerrainInputs.sample(segments, List.of(p(0), p(4)), 0,
                ignored -> Map.of(key(-1), sample(72), key(1), sample(74), key(4), sample(81)),
                AccurateHeightSample::worldSurfaceWg, p -> { reads.add(p); return 99; });
        // 中心缺样仍保持原回落读取，但不得用扁平端点Y=0覆盖有效宽度样本。
        assertEquals(List.of(p(0)), reads);
        assertArrayEquals(new int[]{72, 81}, input.terrainY());
        assertArrayEquals(new int[]{72, 81}, input.footprintSupport());
        assertArrayEquals(new int[]{72, 81}, input.base());
    }

    @Test
    void emptyFootprintRetainsSampledCenterAndDoesNotInventWidthSupport() {
        AtomicInteger reads = new AtomicInteger();
        var input = TargetTerrainInputs.sample(List.of(new RoadSegmentPlacement(p(0), List.of())),
                List.of(p(0)), 0, ignored -> Map.of(key(0), sample(81)),
                AccurateHeightSample::worldSurfaceWg, p -> { reads.incrementAndGet(); return 99; });
        assertEquals(1, reads.get());
        assertArrayEquals(new int[]{81}, input.terrainY());
        assertArrayEquals(new int[]{81}, input.footprintSupport());
    }

    @Test
    void interruptionStopsBeforeCallingSamplingOrWorldPorts() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> TargetTerrainInputs.sample(
                    List.of(new RoadSegmentPlacement(p(0), List.of(p(0)))), List.of(p(0)), 0,
                    ignored -> { throw new AssertionError("sampling after cancellation"); },
                    AccurateHeightSample::worldSurfaceWg,
                    ignored -> { throw new AssertionError("world read after cancellation"); }));
        } finally { Thread.interrupted(); }
    }

    private static BlockPos p(int x) { return new BlockPos(x, 0, 0); }
    private static long key(int x) { return AccurateHeightSample.key(x, 0); }
    private static AccurateHeightSample sample(int y) { return new AccurateHeightSample(y, y - 5, y + 3); }
}
