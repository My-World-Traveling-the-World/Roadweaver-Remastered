package net.shiroha233.roadweaver.generation;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 删路后的重规划覆盖旧档缺归属道路、仍存在的连接以及已经发布的替代道路。 */
final class RoadDependencyReplannerTest {
    private static final BlockPos START = new BlockPos(-20, 64, 8);
    private static final BlockPos END = new BlockPos(40, 64, 8);

    @Test void ownerlessLegacyRoadRecoversAConnectionFromItsPhysicalEndpoints() {
        var recovered = RoadDependencyReplanner.candidates(List.of(), List.of(road(false)), List.of());
        assertEquals(List.of(new StructureConnection(START, END)), recovered);
    }

    @Test void deletedOwnedConnectionIsNotRecreatedAndAReplacementIsPreserved() {
        var road = road(true);
        assertTrue(RoadDependencyReplanner.candidates(List.of(), List.of(road), List.of()).isEmpty());
        var connection = new StructureConnection(START, END);
        assertEquals(List.of(connection), RoadDependencyReplanner.candidates(List.of(connection), List.of(road), List.of()));
        assertTrue(RoadDependencyReplanner.candidates(List.of(connection), List.of(road), List.of(road)).isEmpty());
        assertTrue(RoadDependencyReplanner.candidates(List.of(), List.of(road(false)), List.of(road)).isEmpty());
    }

    private static RoadData road(boolean owned) {
        return new RoadData(3, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(START, List.of(START)), new RoadSegmentPlacement(END, List.of(END))),
                List.of(), List.of(64, 64), owned ? PlanningUtils.pos2dKey(START) : RoadData.NO_OWNER_2D,
                owned ? PlanningUtils.pos2dKey(END) : RoadData.NO_OWNER_2D);
    }
}
