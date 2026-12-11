/* 文件职责：同一测量入口分别加载新旧仓编译产物，记录真实寻路调用的耗时与调用线程分配量。 */
package net.shiroha233.roadweaver.tuning;

import com.sun.management.ThreadMXBean;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** 测量原始寻路，采样来自相同合成地形。各策略仍使用其自身代价，分配量仅覆盖调用线程。 */
public final class SharedSearchBenchmark {
    private static final String ROOT = "net.shiroha233.roadweaver.";

    private SharedSearchBenchmark() {}

    public static void main(String[] args) throws Exception {
        String[] algorithms = {"BAND"};
        int seedFrom = 0, seedTo = 15, warmup = 16, repeats = 3;
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--algorithms" -> algorithms = args[++index].split(",");
                case "--seed-from" -> seedFrom = Integer.parseInt(args[++index]);
                case "--seed-to" -> seedTo = Integer.parseInt(args[++index]);
                case "--warmup" -> warmup = Integer.parseInt(args[++index]);
                case "--repeats" -> repeats = Integer.parseInt(args[++index]);
                default -> throw new IllegalArgumentException("未知参数 " + args[index]);
            }
        }
        if (seedTo < seedFrom || warmup < 0 || repeats < 1) throw new IllegalArgumentException("种子、预热或重复次数无效");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        ThreadMXBean allocation = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (allocation.isThreadAllocatedMemorySupported()) allocation.setThreadAllocatedMemoryEnabled(true);
        System.out.printf("java=%s warmup=%d repeats=%d step=4 endpoints=64,64..960,960 searchWidth=1 allocationScope=calling-thread%n",
                System.getProperty("java.version"), warmup, repeats);
        System.out.println("algorithm,seed,repeat,found,searchMs,threadAllocatedBytes,nodes,length,maxGrade,waterNodes");
        for (String algorithm : algorithms) {
            var strategy = new Strategy(algorithm);
            for (int index = 0; index < warmup; index++) {
                strategy.run(seedFrom + index % (seedTo - seedFrom + 1), -1, allocation);
            }
            for (int repeat = 0; repeat < repeats; repeat++) {
                for (int seed = seedFrom; seed <= seedTo; seed++) strategy.run(seed, repeat, allocation);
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

        @SuppressWarnings({"unchecked", "rawtypes"})
        private Strategy(String name) throws Exception {
            this.name = name;
            Class<? extends Enum> algorithmType = (Class<? extends Enum>) Class.forName(
                    ROOT + "config.sub.PathfindingCostConfig$PathfindingAlgorithm");
            algorithm = Enum.valueOf(algorithmType, name);
            configType = Class.forName(ROOT + "config.sub.PathfindingCostConfig");
            create = Class.forName(ROOT + "pathfinding.PathfinderFactory").getMethod("create", algorithmType);
            var pathfinder = Class.forName(ROOT + "pathfinding.Pathfinder");
            search = Arrays.stream(pathfinder.getMethods()).filter(method -> method.getName().equals("findRawPath"))
                    .findFirst().orElseThrow();
            boolean modern = search.getParameterCount() == 6;
            setStep = configType.getMethod(modern ? "setPathGridStep" : "setAStarStep", int.class);
            openScope = modern ? Class.forName(ROOT + "pathlogic.structures.BenchmarkPlanningScope")
                    .getMethod("openWithoutStructures") : null;
            System.out.println("loaded=" + name + " source=" + pathfinder.getProtectionDomain().getCodeSource().getLocation());
        }

        private void run(int seed, int repeat, ThreadMXBean allocation) throws Exception {
            var terrain = new SyntheticTerrain(seed);
            var field = new SyntheticTerrainField(terrain, 4);
            var start = new BlockPos(64, terrain.surfaceY(64, 64), 64);
            var end = new BlockPos(960, terrain.surfaceY(960, 960), 960);
            Object config = configType.getConstructor().newInstance();
            setStep.invoke(config, 4);
            Object finder = create.invoke(null, algorithm);
            Object[] inputs = search.getParameterCount() == 6
                    ? new Object[]{start, end, null, null, field, config}
                    : new Object[]{start, end, null, 50_000, null, field, config};
            Object result;
            long elapsed, bytes;
            try (var ignored = openScope == null ? null : (AutoCloseable) openScope.invoke(null)) {
                long beforeBytes = allocated(allocation);
                long before = System.nanoTime();
                result = search.invoke(finder, inputs);
                elapsed = System.nanoTime() - before;
                long afterBytes = allocated(allocation);
                bytes = beforeBytes < 0 || afterBytes < 0 ? -1 : afterBytes - beforeBytes;
            }
            if (repeat < 0) return;
            boolean found = (boolean) result.getClass().getMethod("hasRawPath").invoke(result);
            @SuppressWarnings("unchecked")
            List<BlockPos> path = (List<BlockPos>) result.getClass().getMethod("rawPath").invoke(result);
            path = path == null ? List.of() : path;
            var quality = RouteQualityMetrics.of(path, terrain);
            System.out.printf(Locale.ROOT, "%s,%d,%d,%s,%.3f,%d,%d,%.3f,%.4f,%d%n",
                    name, seed, repeat, found, elapsed / 1_000_000.0, bytes, path.size(),
                    quality.pathLength, quality.maxGrade, quality.waterNodeCount);
        }
    }

    private static long allocated(ThreadMXBean allocation) {
        return allocation.isThreadAllocatedMemorySupported()
                ? allocation.getThreadAllocatedBytes(Thread.currentThread().threadId()) : -1;
    }
}
