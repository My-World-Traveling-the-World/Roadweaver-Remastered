/* 文件职责：给两个独立进程提供相同的端点绑定、剖面窗口、路线摘要和输入指纹。 */
package net.shiroha233.roadweaver.tuning;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;

final class ProfileReplayMetrics {
    private ProfileReplayMetrics() {}

    private static final boolean TRACE_MEMORY = Boolean.getBoolean("roadweaver.replayMemory");

    /** 单线程离线入口在阶段完成时打点。线程累计分配量与当时全堆用量分别记录。 */
    static void memory(String phase) {
        if (!TRACE_MEMORY) return;
        var threads = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        System.out.println("PROFILE_MEMORY " + phase + " " + ManagementFactory.getRuntimeMXBean().getUptime()
                + " " + threads.getCurrentThreadAllocatedBytes() + " " + heap.getUsed() + " " + heap.getCommitted());
    }

    record Endpoints(BlockPos start, BlockPos end) {}

    /** 搜索导出使用种子、X、Z、Y 的列序，末尾可附水体标记。 */
    static List<BlockPos> readPath(Path file, long seed) throws IOException {
        Pattern point = Pattern.compile("^" + Pattern.quote(Long.toString(seed))
                + "\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)(?:\\s+W)?$");
        List<BlockPos> path = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            var match = point.matcher(line.trim());
            if (match.matches()) {
                int x = Integer.parseInt(match.group(1));
                int z = Integer.parseInt(match.group(2));
                int y = Integer.parseInt(match.group(3));
                path.add(new BlockPos(x, y, z));
            }
        }
        if (path.isEmpty()) throw new IllegalArgumentException("文件中没有该种子的站点：" + file);
        return path;
    }

    static void stage(List<Map<String, Object>> stages, String name, RoadData road, Endpoints endpoints) {
        var profile = profile(road);
        var quality = RouteQualityMetrics.of(profile, (x, z) -> false);
        var result = new LinkedHashMap<String, Object>();
        result.put("stage", name);
        result.put("stations", profile.size());
        result.put("start", profile.getFirst().toShortString());
        result.put("end", profile.getLast().toShortString());
        result.put("length", quality.pathLength);
        result.put("maxGrade", quality.maxGrade);
        result.put("absYDelta", quality.totalClimb);
        result.put("gradeWindowBlocks", GradeCap.riseStations(GradeCap.current()) * GradeCap.stationSpacing(GradeCap.current()));
        result.put("maxWindowGrade", maxWindowGrade(profile));
        if (endpoints != null) result.put("endpointDeltas", endpointDeltas(profile, endpoints));
        result.put("spans", road.spans().stream().map(span -> span.type() + " " + span.start() + " -> " + span.end()).toList());
        stages.add(result);
        memory(name);
    }

    static List<BlockPos> profile(RoadData road) {
        return java.util.stream.IntStream.range(0, road.targetY().size())
                .mapToObj(i -> road.roadSegmentList().get(i).middlePos().atY(road.targetY().get(i))).toList();
    }

    /** 分段线性剖面的极值可以把任一窗口边界放在站上，双向扫描覆盖两类窗口。 */
    static double maxWindowGrade(List<BlockPos> profile) {
        return maxWindowGrade(profile, GradeCap.current());
    }

    /** 汇总独立进程产物时使用原回放的坡档。 */
    static double maxWindowGrade(List<BlockPos> profile, GradeCap.Mode mode) {
        double window = GradeCap.riseStations(mode) * GradeCap.stationSpacing(mode);
        return Math.max(maxForwardWindowGrade(profile, window), maxForwardWindowGrade(profile.reversed(), window));
    }

    private static double maxForwardWindowGrade(List<BlockPos> profile, double window) {
        double maximum = 0;
        for (int first = 0; first + 1 < profile.size(); first++) {
            double run = 0;
            for (int next = first + 1; next < profile.size(); next++) {
                var before = profile.get(next - 1);
                var after = profile.get(next);
                double edge = horizontal(before, after);
                if (edge == 0) continue;
                if (run + edge >= window) {
                    double y = before.getY() + (after.getY() - before.getY()) * (window - run) / edge;
                    maximum = Math.max(maximum, Math.abs(y - profile.get(first).getY()) / window);
                    break;
                }
                run += edge;
            }
        }
        return maximum;
    }

    static Map<String, Object> endpointDeltas(List<BlockPos> path, Endpoints endpoints) {
        return Map.of("start", path.getFirst().subtract(endpoints.start()).toShortString(),
                "end", path.getLast().subtract(endpoints.end()).toShortString());
    }

    /** 端点容差产生的短尾段显式补接，原搜索结果和偏差保留在报告中。 */
    static List<BlockPos> bindEndpoints(List<BlockPos> source, Endpoints endpoints) {
        var result = new ArrayList<>(source);
        if (horizontal(result.getFirst(), endpoints.start()) == 0) result.set(0, endpoints.start());
        else result.addFirst(endpoints.start());
        if (horizontal(result.getLast(), endpoints.end()) == 0) result.set(result.size() - 1, endpoints.end());
        else result.addLast(endpoints.end());
        return List.copyOf(result);
    }

    static double horizontal(BlockPos first, BlockPos second) {
        return Math.hypot((double) first.getX() - second.getX(), (double) first.getZ() - second.getZ());
    }

    static BlockPos position(String value) {
        var coordinates = value.split(",\\s*");
        if (coordinates.length != 3) throw new IllegalArgumentException("端点坐标须为 x,y,z");
        return new BlockPos(Integer.parseInt(coordinates[0]), Integer.parseInt(coordinates[1]), Integer.parseInt(coordinates[2]));
    }

    static String digest(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
