package net.shiroha233.roadweaver.pathlogic.junction;

import static org.junit.jupiter.api.Assertions.*;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;
import org.junit.jupiter.api.Test;

class ParallelBridgeReuseTest {
    @Test void twoStoredBridgesKeepOneDeckAndTheEarlierVillageConnection() throws IOException {
        var donor = road("owner", 0, false, false);
        var original = road("branch", 0, false, false);
        for (var owner : List.of(donor, road("owner", 0, true, false))) {
            var joined = ParallelBridgeReuse.connect(owner, original);
            assertNotNull(joined);
            assertEquals(2, joined.spans().size());
            assertTrue(joined.spans().contains(original.spans().getLast()));
            assertTrue(joined.spans().stream().allMatch(s -> s.type() == SpanType.NETWORK_REUSE));
            assertEquals(original.roadSegmentList().getFirst(), joined.roadSegmentList().getFirst());
            assertEquals(original.roadSegmentList().getLast(), joined.roadSegmentList().getLast());
            assertNull(ParallelBridgeReuse.connect(owner, joined));
        }
    }

    @Test void separateLevelsAndMissingDonorStationsRemainIndependent() throws IOException {
        var branch = road("branch", 0, false, false);
        assertNull(ParallelBridgeReuse.connect(road("owner", 6, false, false), branch));
        assertNull(ParallelBridgeReuse.connect(road("owner", 0, false, true), branch));
    }

    private static RoadData road(String route, int lift, boolean reverse, boolean gap) throws IOException {
        var centers = new ArrayList<BlockPos>();
        var heights = new ArrayList<Integer>();
        var bridge = new ArrayList<BlockPos>();
        try (var lines = new BufferedReader(new InputStreamReader(
                ParallelBridgeReuseTest.class.getResourceAsStream("/bridges/parallel-shores.csv"), StandardCharsets.UTF_8))) {
            for (String line : lines.lines().filter(s -> s.startsWith(route + ",")).toList()) {
                String[] fields = line.split(",");
                var center = new BlockPos(Integer.parseInt(fields[1]), Integer.parseInt(fields[3]), Integer.parseInt(fields[2]));
                centers.add(center);
                heights.add(Integer.parseInt(fields[4]) + lift);
                if (fields[5].equals("1")) bridge.add(center);
            }
        }
        var spans = new ArrayList<RoadSpan>();
        spans.add(new RoadSpan(bridge.getFirst(), bridge.getLast(), SpanType.BRIDGE));
        if (gap) spans.add(new RoadSpan(bridge.get(6), bridge.get(7), SpanType.PROTECTED_GAP));
        if (route.equals("branch")) spans.add(new RoadSpan(centers.getFirst(), centers.get(3), SpanType.NETWORK_REUSE));
        var stations = PathWidthRasterizer.rasterizeStations(reverse ? centers.reversed() : centers, 5);
        return new RoadData(5, 0, List.of(), List.of(), stations, spans,
                reverse ? heights.reversed() : heights, 1L, route.equals("owner") ? 2L : 3L);
    }
}
