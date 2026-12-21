package net.shiroha233.roadweaver.pathfinding.sampling;

import java.nio.file.Path;
import java.util.List;
import net.minecraft.core.BlockPos;

/** 跨包行为回归使用正式缓存与认领流程，只替换实际地形后端。 */
public final class AccurateSamplerFixture {
    private AccurateSamplerFixture() {}

    public static AccurateHeightSampler create(AccurateHeightBackend backend) {
        return new AccurateHeightSampler(null, backend, AccurateSampleStore.noop());
    }

    public static RoadTerrainCapture capture(Path folder, List<BlockPos> path, int width) {
        var route = new RoadTerrainCapture.Route("fixture", "minecraft:overworld", 1L, 63,
                path.getFirst(), path.getLast(), width, 2, 4189, "{\"fixture\":true}");
        var capture = new RoadTerrainCapture(null, folder, route);
        RoadTerrainCapture.recordChoices(List.of(path));
        return capture;
    }
}
