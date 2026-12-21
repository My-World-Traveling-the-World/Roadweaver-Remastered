/* 文件职责：验证局搜断面复用在分支、端点、缺采和水体变化时保持原判据。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LocalFoldCacheTest {
    @Test
    void sharedBranchesMatchTheFullPathSectionsAcrossWidthsAndModes() {
        var random = new Random(20261217L);
        var path = new ArrayList<BlockPos>();
        path.add(new BlockPos(0, 64, 0));
        for (int i = 1; i < 65; i++) {
            var before = path.getLast();
            int dx = random.nextInt(-2, 3), dz = random.nextInt(-2, 3);
            if (dx == 0 && dz == 0) dx = 1;
            path.add(before.offset(dx, random.nextInt(-1, 2), dz));
        }
        for (int width : new int[]{1, 3, 5, 7, 9}) {
            var cache = new PathMetricsOps.LocalFoldCache(width, null, null);
            for (int end = 8; end < path.size(); end += 3) {
                var prefix = path.subList(0, end);
                for (int mode = 0; mode < 3; mode++) {
                    boolean[] tunnel = new boolean[prefix.size()];
                    for (int i = 0; i < tunnel.length; i++) tunnel[i] = mode == 1 || mode == 2 && i % 4 != 0;
                    assertEquals(PathMetricsOps.findStableLocalFold(prefix, width, tunnel),
                            cache.find(prefix, tunnel), "分支前缀保持相同冲突及站号");
                    // 同一前缀从不同方向延伸，稳定断面的复用不能吸收另一个分支的尾部。
                    for (int side : new int[]{-1, 1}) {
                        var branch = new ArrayList<>(prefix);
                        branch.add(prefix.getLast().offset(2, side, side));
                        var branchModes = Arrays.copyOf(tunnel, branch.size());
                        branchModes[branch.size() - 1] = mode != 0;
                        assertEquals(PathMetricsOps.findStableLocalFold(branch, width, branchModes),
                                cache.find(branch, branchModes), "不同后继不能共用已变化的断面");
                    }
                }
            }
        }
    }

    @Test
    void terrainEvidenceIsRecheckedAfterGeometryWasReused() {
        var path = realMountainReturn();
        var tunnel = new boolean[path.size()];
        Arrays.fill(tunnel, true);
        var samples = new HashMap<Long, AccurateHeightSample>();
        var heights = new HashMap<Long, Integer>();
        for (int x = 1325; x <= 1360; x++) {
            for (int z = 1500; z <= 1535; z++) {
                long key = AccurateHeightSample.key(x, z);
                samples.put(key, new AccurateHeightSample(300, 300, 300));
                heights.put(key, 300);
            }
        }
        var cache = new PathMetricsOps.LocalFoldCache(5, samples, heights);
        var confirmed = cache.find(path, tunnel);
        assertNotNull(confirmed);
        assertFalse(confirmed.deferred());
        long key = AccurateHeightSample.key(confirmed.column().getX(), confirmed.column().getZ());
        samples.remove(key);
        var missing = cache.find(path, tunnel);
        assertEquals(PathMetricsOps.findStableLocalFold(path, 5, tunnel, samples, heights), missing);
        assertTrue(missing.deferred());
        assertEquals("missing_shell_sample", missing.deferredReason());
        samples.put(key, new AccurateHeightSample(301, 300, 300));
        var wet = cache.find(path, tunnel);
        assertEquals(PathMetricsOps.findStableLocalFold(path, 5, tunnel, samples, heights), wet);
        assertEquals("wet_shell", wet.deferredReason());
        samples.put(key, new AccurateHeightSample(300, 300, 300));
        assertEquals(confirmed, cache.find(path, tunnel), "补齐证据后原干壳判据恢复");
    }

    @Test
    void repeatedColumnsAndChangedHeightsKeepCompatibilitySections() {
        var path = realMountainReturn();
        var cache = new PathMetricsOps.LocalFoldCache(5, null, null);
        var tunnel = new boolean[path.size()];
        Arrays.fill(tunnel, true);
        cache.find(path, tunnel);
        var repeated = new ArrayList<>(path);
        repeated.add(4, repeated.get(3).above());
        var repeatedModes = new boolean[repeated.size()];
        Arrays.fill(repeatedModes, true);
        assertEquals(PathMetricsOps.findStableLocalFold(repeated, 5, repeatedModes),
                cache.find(repeated, repeatedModes), "相邻同列仍沿用正式累计距离提示");
        for (int station : new int[]{0, 6, path.size() - 1}) {
            var changed = new ArrayList<>(path);
            changed.set(station, changed.get(station).above(3));
            assertEquals(PathMetricsOps.findStableLocalFold(changed, 5, tunnel),
                    cache.find(changed, tunnel), "原列高程变化必须重新准备断面");
        }
    }

    @Test
    void incrementalSiblingPreparationMatchesFullCandidateRebuild() {
        var random = new Random(20261219L);
        var route = realMountainReturn();
        for (int width : new int[]{1, 3, 5, 7, 9}) {
            var prepared = new PathMetricsOps.LocalFoldCache(width, null, null).candidateBuffer();
            for (int end = 4; end < route.size(); end++) {
                var parent = route.subList(0, end);
                boolean[] parentModes = new boolean[parent.size()];
                for (int i = 0; i < parentModes.length; i++) parentModes[i] = random.nextBoolean();
                prepared.prepareParent(parent, parentModes);
                for (int branch = 0; branch < 5; branch++) {
                    BlockPos last = parent.getLast();
                    int dx = random.nextInt(-2, 3), dz = random.nextInt(-2, 3);
                    if (dx == 0 && dz == 0) dx = 1;
                    var endpoint = last.offset(dx, random.nextInt(-2, 3), dz);
                    boolean endpointTunnel = random.nextBoolean();
                    var candidate = new ArrayList<>(parent);
                    candidate.add(endpoint);
                    var modes = Arrays.copyOf(parentModes, candidate.size());
                    modes[modes.length - 1] = endpointTunnel;
                    assertEquals(PathMetricsOps.findStableLocalFold(candidate, width, modes),
                            prepared.findCandidate(endpoint, endpointTunnel),
                            "增量分支必须与整条候选重建一致 width=" + width + " parentEnd=" + end + " branch=" + branch);
                }
            }
        }
    }

    @Test
    void spareBufferCapacityMustNotTurnADryTunnelBendIntoAConflict() {
        int[][] points = {{0,64,0},{0,65,-2},{2,65,-2},{2,65,0},{2,65,2},{4,66,0},
                {6,66,2},{8,67,4},{10,67,6},{10,68,4},{12,68,2},{14,69,4},
                {16,69,4},{18,70,4},{20,70,4},{22,70,2},{20,70,0},{22,70,0},
                {24,70,2},{22,71,2},{22,71,0},{24,71,0},{26,71,0},{28,72,0},{30,72,0}};
        var path = Arrays.stream(points).map(p -> new BlockPos(p[0], p[1], p[2])).toList();
        var tunnel = new boolean[path.size()];
        Arrays.fill(tunnel, true);
        var prepared = new PathMetricsOps.LocalFoldCache(5, null, null).candidateBuffer();
        prepared.prepareParent(path.subList(0, path.size() - 1), Arrays.copyOf(tunnel, tunnel.length - 1));
        assertNull(PathMetricsOps.findStableLocalFold(path, 5, tunnel));
        assertNull(prepared.findCandidate(path.getLast(), true),
                "缓冲区预留容量不能让旧洞段误用起点高度而被硬拒");
    }

    @Test
    void risingAndRepeatedColumnBranchesMatchCompleteProfiles() {
        var random = new Random(20261221L);
        for (int width : new int[]{3, 5, 7}) {
            var prepared = new PathMetricsOps.LocalFoldCache(width, null, null).candidateBuffer();
            for (int trial = 0; trial < 48; trial++) {
                var parent = new ArrayList<BlockPos>();
                parent.add(new BlockPos(0, 64, 0));
                int size = random.nextInt(16, 36);
                for (int i = 1; i < size; i++) {
                    int dx = random.nextInt(-1, 2), dz = random.nextInt(-1, 2);
                    if (dx == 0 && dz == 0) dx = 1;
                    parent.add(parent.getLast().offset(2 * dx, i % 2, 2 * dz));
                }
                if (trial % 3 == 0) parent.add(4, parent.get(3).above());
                var modes = new boolean[parent.size()];
                Arrays.fill(modes, true);
                prepared.prepareParent(parent, modes);
                for (var end : List.of(parent.getLast().offset(2, 1, 0),
                        parent.getLast().offset(0, 0, -2), parent.getLast().above())) {
                    var path = new ArrayList<>(parent);
                    path.add(end);
                    var completeModes = Arrays.copyOf(modes, path.size());
                    completeModes[completeModes.length - 1] = true;
                    assertEquals(PathMetricsOps.findStableLocalFold(path, width, completeModes),
                            prepared.findCandidate(end, true),
                            "上坡与同列分支必须使用完整高程序列 width=" + width + " trial=" + trial);
                }
            }
        }
    }

    private static List<BlockPos> realMountainReturn() {
        // 历史高山回折保留真实三维站序，覆盖洞壳邻站与路面共列。
        int[][] points = {{1341,152,1527},{1340,151,1526},{1339,151,1525},{1338,151,1524},
                {1338,151,1523},{1338,150,1522},{1338,150,1521},{1338,149,1520},
                {1338,149,1519},{1338,148,1518},{1338,148,1517},{1338,147,1516},
                {1339,147,1517},{1340,146,1518},{1341,146,1517},{1342,145,1516},
                {1343,145,1517},{1344,144,1518},{1345,144,1519},{1346,143,1520}};
        return Arrays.stream(points).map(p -> new BlockPos(p[0], p[1], p[2])).toList();
    }
}
