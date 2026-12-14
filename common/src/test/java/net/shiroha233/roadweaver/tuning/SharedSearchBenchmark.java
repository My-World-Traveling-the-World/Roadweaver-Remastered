/* 文件职责：同一测量入口分别加载新旧仓编译产物，记录真实寻路耗时及可选的JVM内存指标。 */
package net.shiroha233.roadweaver.tuning;

import com.sun.management.ThreadMXBean;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** 同一合成种子或存档地形CSV上的原始寻路，各策略沿用自身代价，输出可交共同评分入口。 */
public final class SharedSearchBenchmark {
    private static final String ROOT = "net.shiroha233.roadweaver.";

    private SharedSearchBenchmark() {}

    public static void main(String[] args) throws Exception {
        String[] algorithms = {"BAND"};
        int seedFrom = 0, seedTo = 15, warmup = 16, repeats = 3;
        boolean measureMemory = false;
        Path terrainFile = null, dumpPaths = null;
        BlockPos start = new BlockPos(64, 0, 64), end = new BlockPos(960, 0, 960);
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--algorithms" -> algorithms = args[++index].split(",");
                case "--seed-from" -> seedFrom = Integer.parseInt(args[++index]);
                case "--seed-to" -> seedTo = Integer.parseInt(args[++index]);
                case "--warmup" -> warmup = Integer.parseInt(args[++index]);
                case "--repeats" -> repeats = Integer.parseInt(args[++index]);
                case "--measure-memory" -> measureMemory = true;
                case "--terrain-file" -> terrainFile = Path.of(args[++index]);
                case "--start" -> start = endpoint(args[++index]);
                case "--end" -> end = endpoint(args[++index]);
                case "--dump-paths" -> dumpPaths = Path.of(args[++index]);
                default -> throw new IllegalArgumentException("未知参数 " + args[index]);
            }
        }
        if (seedTo < seedFrom || warmup < 0 || repeats < 1) throw new IllegalArgumentException("种子、预热或重复次数无效");
        var scenario = new Scenario(terrainFile == null ? null : RealTerrain.load(terrainFile.toString()), start, end, dumpPaths);
        if (scenario.real() != null && (!scenario.real().contains(start.getX(), start.getZ())
                || !scenario.real().contains(end.getX(), end.getZ()))) {
            throw new IllegalArgumentException("寻路端点缺少CSV地形样本");
        }
        if (dumpPaths != null) Files.createDirectories(dumpPaths);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        ThreadMXBean allocation = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (allocation.isThreadAllocatedMemorySupported()) allocation.setThreadAllocatedMemoryEnabled(true);
        var heapPools = measureMemory ? ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(pool -> pool.getType() == MemoryType.HEAP).toList() : List.<MemoryPoolMXBean>of();
        System.out.printf("java=%s warmup=%d repeats=%d step=4 endpoints=%d,%d..%d,%d searchWidth=1 memory=%s%n",
                System.getProperty("java.version"), warmup, repeats, start.getX(), start.getZ(), end.getX(), end.getZ(), measureMemory);
        System.out.println(terrainFile == null ? "terrain=synthetic-per-seed"
                : "terrain=csv inputSha256=" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(Files.readAllBytes(terrainFile))) + " bounds=" + scenario.real().minX() + ","
                        + scenario.real().minZ() + ".." + scenario.real().maxX() + "," + scenario.real().maxZ());
        System.out.println("allocationScope=calling-thread jvmAllocationScope=all-platform-threads "
                + "heapScope=sum-of-pool-peaks-upper-bound heapBaseline=includes-preexisting-live-objects memoryDisabled=-1");
        System.out.println("algorithm,seed,repeat,found,searchMs,threadAllocatedBytes,jvmAllocatedBytes,heapPoolPeakUpperBytes,nodes,length,maxGrade,waterNodes");
        for (String algorithm : algorithms) {
            var strategy = new Strategy(algorithm, scenario);
            for (int index = 0; index < warmup; index++) {
                strategy.run(seedFrom + index % (seedTo - seedFrom + 1), -1, allocation, heapPools);
            }
            for (int repeat = 0; repeat < repeats; repeat++) {
                for (int seed = seedFrom; seed <= seedTo; seed++) strategy.run(seed, repeat, allocation, heapPools);
            }
        }
    }

    private static BlockPos endpoint(String text) {
        String[] coordinates = text.split(",", -1);
        if (coordinates.length != 2) throw new IllegalArgumentException("端点格式应为x,z");
        return new BlockPos(Integer.parseInt(coordinates[0]), 0, Integer.parseInt(coordinates[1]));
    }

    /** CSV只加载一次；地形构造、输出和质量评分均在寻路计时区间之外。 */
    private record Scenario(RealTerrain real, BlockPos start, BlockPos end, Path dumpPaths) {
        PathTerrainField field(int seed) {
            return real == null ? new SyntheticTerrainField(new SyntheticTerrain(seed), 4) : new RealTerrainField(real, 4);
        }

        void dump(String algorithm, int seed, int repeat, List<BlockPos> path, PathTerrainField field) throws Exception {
            if (dumpPaths == null) return;
            Path destination = dumpPaths.resolve(algorithm + "-" + seed + "-" + repeat + ".txt");
            try (var writer = Files.newBufferedWriter(destination)) {
                for (var position : path) {
                    writer.write(seed + " " + position.getX() + " " + position.getZ() + " " + position.getY()
                            + (field.isColumnWater(position.getX(), position.getZ()) ? " W" : ""));
                    writer.newLine();
                }
            }
        }
    }

    /** 仅在新旧接口签名边界使用反射，执行的是对应运行时中的正式寻路器。 */
    private static final class Strategy {
        private final String name;
        private final Object algorithm;
        private final Class<?> configType;
        private final Method create;
        private final Method setStep;
        private final Method search;
        private final Method openScope;
        private final Scenario scenario;

        @SuppressWarnings({"unchecked", "rawtypes"})
        private Strategy(String name, Scenario scenario) throws Exception {
            this.name = name;
            this.scenario = scenario;
            Class<? extends Enum> algorithmType = (Class<? extends Enum>) Class.forName(
                    ROOT + "config.sub.PathfindingCostConfig$PathfindingAlgorithm");
            algorithm = Enum.valueOf(algorithmType, name);
            configType = Class.forName(ROOT + "config.sub.PathfindingCostConfig");
            var pathfinder = Class.forName(ROOT + "pathfinding.Pathfinder");
            search = Arrays.stream(pathfinder.getMethods()).filter(method -> method.getName().equals("findRawPath"))
                    .findFirst().orElseThrow();
            boolean modern = search.getParameterCount() == 6;
            // 按运行时的寻路签名选工厂，冻结旧仓的七参入口仍使用原包名。
            String factory = modern ? "solverbridge.PathfinderFactory" : "pathfinding.PathfinderFactory";
            create = Class.forName(ROOT + factory).getMethod("create", algorithmType);
            setStep = configType.getMethod(modern ? "setPathGridStep" : "setAStarStep", int.class);
            openScope = modern ? Class.forName(ROOT + "pathlogic.structures.BenchmarkPlanningScope")
                    .getMethod("openWithoutStructures") : null;
            System.out.println("loaded=" + name + " source=" + pathfinder.getProtectionDomain().getCodeSource().getLocation());
        }

        private void run(int seed, int repeat, ThreadMXBean allocation, List<MemoryPoolMXBean> heapPools) throws Exception {
            var field = scenario.field(seed);
            var start = scenario.start().atY(field.height(scenario.start().getX(), scenario.start().getZ()));
            var end = scenario.end().atY(field.height(scenario.end().getX(), scenario.end().getZ()));
            Object config = configType.getConstructor().newInstance();
            setStep.invoke(config, 4);
            Object finder = create.invoke(null, algorithm);
            Object[] inputs = search.getParameterCount() == 6
                    ? new Object[]{start, end, null, null, field, config}
                    : new Object[]{start, end, null, 50_000, null, field, config};
            Object result;
            long elapsed, bytes, jvmBytes, heapPeak;
            try (var ignored = openScope == null ? null : (AutoCloseable) openScope.invoke(null)) {
                heapPools.forEach(MemoryPoolMXBean::resetPeakUsage);
                long beforeJvmBytes = heapPools.isEmpty() ? -1 : allocation.getTotalThreadAllocatedBytes();
                long beforeBytes = allocated(allocation);
                long before = System.nanoTime();
                result = search.invoke(finder, inputs);
                elapsed = System.nanoTime() - before;
                long afterBytes = allocated(allocation);
                long afterJvmBytes = heapPools.isEmpty() ? -1 : allocation.getTotalThreadAllocatedBytes();
                bytes = difference(beforeBytes, afterBytes);
                jvmBytes = difference(beforeJvmBytes, afterJvmBytes);
                // 各池的峰值可能出现在不同时间，相加只表示本次调用区间的堆用量上界。
                // 上界包括调用前已存活对象，观测范围只覆盖JVM堆。
                heapPeak = heapPools.isEmpty() ? -1 : heapPools.stream().mapToLong(pool -> pool.getPeakUsage().getUsed()).sum();
            }
            if (repeat < 0) return;
            boolean found = (boolean) result.getClass().getMethod("hasRawPath").invoke(result);
            @SuppressWarnings("unchecked")
            List<BlockPos> path = (List<BlockPos>) result.getClass().getMethod("rawPath").invoke(result);
            path = path == null ? List.of() : path;
            var quality = RouteQualityMetrics.of(path, field::isColumnWater);
            scenario.dump(name, seed, repeat, path, field);
            System.out.printf(Locale.ROOT, "%s,%d,%d,%s,%.3f,%d,%d,%d,%d,%.3f,%.4f,%d%n",
                    name, seed, repeat, found, elapsed / 1_000_000.0, bytes, jvmBytes, heapPeak, path.size(),
                    quality.pathLength, quality.maxGrade, quality.waterNodeCount);
        }
    }

    private static long difference(long before, long after) {
        return before < 0 || after < 0 ? -1 : after - before;
    }

    private static long allocated(ThreadMXBean allocation) {
        return allocation.isThreadAllocatedMemorySupported()
                ? allocation.getThreadAllocatedBytes(Thread.currentThread().threadId()) : -1;
    }
}
