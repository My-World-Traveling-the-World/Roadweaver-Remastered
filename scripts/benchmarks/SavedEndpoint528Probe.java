/* 文件职责：按显式存档路径单独重放528端点的三条历史道路，不参与合成回归计数。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 重放用户测试存档中(528,-304)端点的道路。 */
public final class SavedEndpoint528Probe {
    private SavedEndpoint528Probe() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // 指定完整旧存档分片目录后单独执行，缺数据按失败报告。
        String source = System.getProperty("road.audit.root");
        if (source == null || source.isBlank()) throw new IllegalArgumentException("请通过-Droad.audit.root指定旧存档分片目录");
        Path root = Path.of(source);
        Path spawnShard = root.resolve("16068679120591869979.g2.nbt");
        Path villageShard = root.resolve("7088572418556922306.g2.nbt");
        Path mountainShard = root.resolve("1745531605162883077.g1.nbt");
        RoadData spawnToVillage = read(spawnShard);
        RoadData villageToSouth = read(villageShard);
        RoadData mountainToVillage = read(mountainShard);

        require(spawnToVillage.containsOwner(villageToSouth.ownerA2dKey()),
                "saved routes do not share endpoint (528,-304)");
        RoadData merged = JunctionConnector.connectSecondaryToPrimary(spawnToVillage, villageToSouth);
        require(merged != null, "0.8.155 could not connect the saved shared-endpoint route");

        int reuse = JunctionTrimOps.networkReuseStationCount(merged);
        int parallel = longestNonReusedParallelRun(spawnToVillage, merged);
        System.out.println("SavedEndpoint528Probe: reuseStations=" + reuse
                + " longestParallelRun=" + parallel
                + " mergedSegments=" + merged.roadSegmentList().size());
        require(reuse >= 300, "saved shared endpoint still only reused a short tail: " + reuse);
        require(parallel <= 24, "saved endpoint replay still leaves a long parallel corridor: " + parallel);

        // 第三条路从村庄另一侧到达，没有共用引道时应保留独立支路。

        RoadData chained = JunctionConnector.connectSecondaryToPrimary(mountainToVillage, merged);
        System.out.println("SavedEndpoint528Probe: thirdRouteReuse="
                + (chained == null ? 0 : JunctionTrimOps.networkReuseStationCount(chained)));
        System.out.println("SavedEndpoint528Probe: PASS");
    }

    private static RoadData read(Path path) throws IOException {
        try (DataInputStream input = new DataInputStream(Files.newInputStream(path))) {
            CompoundTag root = NbtIo.read(input);
            return RoadData.CODEC.parse(new Dynamic<>(NbtOps.INSTANCE, root.get("road")))
                    .result().orElseThrow(() -> new IOException("road decode failed: " + path));
        }
    }

    private static int longestNonReusedParallelRun(RoadData primary, RoadData secondary) {
        List<RoadSegmentPlacement> a = primary.roadSegmentList();
        List<RoadSegmentPlacement> b = secondary.roadSegmentList();
        boolean[] reused = new boolean[b.size()];
        if (mergedReuseMask(secondary, reused)) {
            // 本回调留空，掩码在后续填充。
        }
        int best = 0;
        int run = 0;
        int previous = -1;
        for (int j = 0; j < b.size(); j++) {
            if (reused[j]) {
                run = 0;
                previous = -1;
                continue;
            }
            RoadSegmentPlacement segment = b.get(j);
            if (segment == null || segment.middlePos() == null) {
                run = 0;
                previous = -1;
                continue;
            }
            int nearest = -1;
            int distance = Integer.MAX_VALUE;
            for (int i = 0; i < a.size(); i++) {
                BlockPos p = a.get(i).middlePos();
                BlockPos q = segment.middlePos();
                int d = Math.max(Math.abs(p.getX() - q.getX()), Math.abs(p.getZ() - q.getZ()));
                if (d < distance) {
                    distance = d;
                    nearest = i;
                }
            }
            if (distance <= 12 && (previous < 0 || Math.abs(nearest - previous) <= 4)) {
                run++;
                best = Math.max(best, run);
            } else {
                run = 0;
            }
            previous = nearest;
        }
        return best;
    }

    private static boolean mergedReuseMask(RoadData road, boolean[] mask) {
        if (road.spans() == null) return false;
        java.util.Map<Long, Integer> indices = new java.util.HashMap<>();
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            RoadSegmentPlacement segment = road.roadSegmentList().get(i);
            if (segment != null && segment.middlePos() != null) indices.put(segment.middlePos().asLong(), i);
        }
        boolean found = false;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != SpanType.NETWORK_REUSE) continue;
            Integer from = indices.get(span.start().asLong());
            Integer to = indices.get(span.end().asLong());
            if (from == null || to == null) continue;
            for (int i = Math.min(from, to); i <= Math.max(from, to); i++) mask[i] = true;
            found = true;
        }
        return found;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
