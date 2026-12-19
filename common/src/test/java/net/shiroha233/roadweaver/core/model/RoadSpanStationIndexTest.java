/* 文件职责：跨度临时端点引用与成稿三维坐标的定位回归。 */
package net.shiroha233.roadweaver.core.model;

import com.mojang.serialization.JsonOps;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class RoadSpanStationIndexTest {
    @Test void coordinateLookupUsesTheMatchingLevelBeforeItsColumnFallback() {
        var centers = java.util.Arrays.asList(new BlockPos(2,64,0), null, new BlockPos(2,80,0));
        assertEquals(2, RoadSpanStationIndex.firstCoordinateMatch(centers, new BlockPos(2,80,0)));
        assertEquals(0, RoadSpanStationIndex.firstCoordinateMatch(centers, new BlockPos(2,72,0)));
        assertEquals(-1, RoadSpanStationIndex.firstCoordinateMatch(centers, new BlockPos(3,80,0)));
        assertEquals(-1, RoadSpanStationIndex.firstCoordinateMatch(centers, null));
    }

    @Test void temporaryReferencesDisambiguateInsertedAndFutureStationsBeforeTheFirstProfile() {
        var original = List.of(new BlockPos(0,150,0),new BlockPos(4,150,0),new BlockPos(4,150,4),
                new BlockPos(2,150,4),new BlockPos(2,150,0));
        var centers = PathPostProcessor.densifyStationGaps(original,1);
        var index = RoadSpanStationIndex.firstMatch(centers);
        assertEquals(2,index.find(centers.get(2)));
        assertEquals(14,index.find(original.get(4)),"后方旧站不能被新插入的同提示站抢走");
        var upper = new RoadSpan(original.get(3),original.get(4),SpanType.TUNNEL);
        var normalized = SpanConflictResolver.normalizeTunnelSpans(List.of(upper),centers);
        assertEquals(1,normalized.size());
        assertEquals(10,index.find(normalized.getFirst().start()));
        assertEquals(14,index.find(normalized.getFirst().end()));
        boolean[] mask = RoadSpanProfileOps.excavationMask(centers,normalized);
        for (int station=0;station<mask.length;station++) assertEquals(station>=10,mask[station],"站="+station);
    }

    @Test void undecidedCodecCoordinatesRejectOnlyWhenAPlanningEndpointActuallyUsesTheAmbiguity() {
        var a = new BlockPos(2,150,0);
        var b = new BlockPos(2,150,0);
        var centers = List.of(new BlockPos(0,150,0),a,new BlockPos(4,150,0),b);
        var index = RoadSpanStationIndex.firstMatch(centers);
        assertEquals(0,index.find(centers.getFirst()),"有非端点重合的路线仍可建立和使用其它索引");
        var encoded = BlockPos.CODEC.encodeStart(JsonOps.INSTANCE,b).getOrThrow();
        var decoded = BlockPos.CODEC.parse(JsonOps.INSTANCE,encoded).getOrThrow();
        assertNotSame(b,decoded);
        var failure = assertThrows(ProfileConflict.Rejected.class,()->index.find(decoded));
        assertEquals(ProfileConflict.Reason.NO_FEASIBLE_PROFILE,failure.conflict().reason());
        assertEquals(decoded,failure.conflict().repairCenter());
        assertThrows(ProfileConflict.Rejected.class,()->index.findExact(decoded));
    }

    @Test void defaultConstructionIndexUsesStableFirstStationFallbackForDecodedAmbiguity() {
        var a = new BlockPos(2,150,0);
        var b = new BlockPos(2,150,0);
        var index = new RoadSpanStationIndex();
        index.add(a,2);
        index.add(b,14);
        var decoded = new BlockPos(2,150,0);
        assertTrue(index.isAmbiguous(decoded));
        assertEquals(2,index.find(decoded),"重读后统一取首站，不中断区块任务");
        assertEquals(2,index.findExact(decoded));
        assertEquals(2,index.find(a));
        assertEquals(2,index.find(b),"成稿原引用和重读坐标使用同一首站");
    }

    @Test void exactMasksKeepTheirOldThreeDimensionalBoundaryAndColumnFallbackKeepsItsOrder() {
        var lower = new BlockPos(2,64,0);
        var upper = new BlockPos(2,80,0);
        var centers = List.of(lower,upper);
        var first = RoadSpanStationIndex.firstMatch(centers);
        var last = new RoadSpanStationIndex();
        last.add(lower,0);
        last.add(upper,1);
        var drifted = new BlockPos(2,72,0);
        assertEquals(0,first.find(drifted));
        assertEquals(0,last.find(drifted));
        assertNull(first.findExact(drifted));
        assertNull(last.findExact(drifted));
        assertEquals(1,first.findExact(new BlockPos(2,80,0)));
    }

    @Test void canonicalFinalHeightsRemainUnambiguousAfterCodecDropsReferenceIdentity() {
        var centers = List.of(new BlockPos(2,64,0),new BlockPos(4,72,0),new BlockPos(2,80,0));
        var span = new RoadSpan(centers.get(1),centers.get(2),SpanType.TUNNEL);
        var decoded = RoadSpan.CODEC.parse(JsonOps.INSTANCE,RoadSpan.CODEC.encodeStart(JsonOps.INSTANCE,span).getOrThrow()).getOrThrow();
        var index = RoadSpanStationIndex.firstMatch(centers);
        assertEquals(1,index.find(decoded.start()));
        assertEquals(2,index.find(decoded.end()));
    }

    @Test void repeatingTheSameReferenceCannotPretendToIdentifyTwoDifferentPlanningStations() {
        var same = new BlockPos(2,150,0);
        var index = RoadSpanStationIndex.firstMatch(List.of(same,new BlockPos(4,150,0),same));
        assertThrows(ProfileConflict.Rejected.class,()->index.find(same));
    }
    @Test void constructionAndPlanningUseTheSameFirstStationForEqualHeightDistance() {
        var centers = List.of(new BlockPos(2,64,0), new BlockPos(4,64,0), new BlockPos(2,80,0));
        var endpoint = new BlockPos(2,72,0);
        assertEquals(RoadSpanStationIndex.firstMatch(centers).find(endpoint),
                RoadSpanStationIndex.constructionMatch(centers).find(endpoint));
        assertEquals(2, RoadSpanStationIndex.constructionMatch(centers).find(new BlockPos(2,80,0)));
    }

    @Test void decodedRepeatedConstructionCoordinatesHaveAStableFirstStationFallback() {
        var centers = List.of(new BlockPos(2,64,0), new BlockPos(4,64,0), new BlockPos(2,64,0));
        var index = RoadSpanStationIndex.constructionMatch(centers);
        assertEquals(0, index.find(new BlockPos(2,64,0)));
        assertEquals(0, index.findExact(centers.getLast()), "成稿选择不再依赖落盘后丢失的对象引用");
    }

}
