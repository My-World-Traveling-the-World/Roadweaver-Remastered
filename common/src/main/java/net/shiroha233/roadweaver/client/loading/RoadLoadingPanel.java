/* 文件职责：把开局各阶段的实际工作量转换成道路卡片上的两项计数、两行详情和当前操作。 */
package net.shiroha233.roadweaver.client.loading;

import java.util.Locale;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot;

/** 只读取一次预热快照。阶段切换时同时替换标题、计数和详情，避免把上一阶段的分母带到下一阶段。 */
public record RoadLoadingPanel(Component heading, Component primary, Component secondary,
        Row first, Row second, Component operation) {
    private static final String PREFIX = "gui.roadweaver.initgen.panel.";

    public record Row(Component label, Component value) {}

    public static Component text(String key, Object... args) {
        return Component.translatable(PREFIX + key, args);
    }

    private static Row row(String label, String value, Object... args) {
        return new Row(text(label), text(value, args));
    }

    private static String number(long value) {
        return value < 1000 ? Long.toString(value) : String.format(Locale.ROOT, "%,d", value);
    }

    /** 只有已知总量时才显示分数，绿色只用于已经处理的部分。 */
    private static Component count(String key, long done, long total) {
        if (total <= 0) return text(key, number(done));
        return text(key, Component.literal(number(done)).withStyle(style -> style.withColor(0x7FD07F))
                .append(Component.literal(" / " + number(total)).withStyle(style -> style.withColor(0xF0E6CC))));
    }

    public static String clock(long millis) {
        long seconds = Math.max(0L, millis) / 1000;
        return (seconds < 600 ? "0" : "") + seconds / 60 + ":" + (seconds % 60 < 10 ? "0" : "") + seconds % 60;
    }


    public static RoadLoadingPanel from(InitialGenerationProgressSnapshot s) {
        if (s.stageLabel().endsWith(".coarse_topology")) {
            return new RoadLoadingPanel(text("topology"), text("endpoints", number(s.planningStartsDone())),
                    text("choosing"), row("range", "network_area"), row("basis", "criteria"),
                    text("op.planning_coarse_topology"));
        }
        if (s.stageLabel().endsWith(".corridor_check")) return structures(s, true);
        return switch (s.stage()) {
            case PLANNING -> structures(s, false);
            case COARSE_SAMPLING -> terrain(s, false, false);
            case EXACT_SAMPLING -> terrain(s, true, false);
            case COARSE_PATHING -> paths(s, false);
            case EXACT_PATHING -> paths(s, true);
            case ROAD_GENERATION -> routes(s);
            case POST_PROCESSING, FINISHED -> post(s);
        };
    }

    private static RoadLoadingPanel structures(InitialGenerationProgressSnapshot s, boolean corridor) {
        int total = s.planningStartsTotal();
        int done = s.planningStartsDone();
        int empty = s.planningEmptyStarts();
        return new RoadLoadingPanel(text(corridor ? "corridor" : "scan"),
                count("tiles", s.planningTilesDone(), s.planningTilesTotal()),
                total > 0 ? count("starts", done, total) : text("counting_starts"),
                row("scan_result", "starts_found", number(Math.max(0, done - empty)), number(empty)),
                total > 0 ? row("load", "starts_left", number(Math.max(0, total - done)), s.activeWorkers())
                        : row("load", "collecting"),
                LoadingOverlayText.operation(s.currentOperation(), corridor
                        ? "op.predicting_road_corridor_structures" : "op.discovering_structures"));
    }

    private static RoadLoadingPanel terrain(InitialGenerationProgressSnapshot s, boolean exact, boolean batch) {
        long total = exact ? s.samplesTotal() : s.tilesTotal();
        long done = exact ? s.samplesDone() : s.tilesLoaded();
        Row sources = exact ? row("sampling_work", "columns", number(done))
                : row("source", "sampled", number(s.tilesSampled()), number(s.tilesFromDisk() + s.tilesFromMemory()));
        return new RoadLoadingPanel(text(exact ? "exact_sampling" : "terrain"),
                count(exact ? "samples" : "terrain_tiles", done, total),
                total > 0 ? text(exact ? "left_columns" : "left_tiles", number(Math.max(0, total - done))) : text("counting"),
                sources, row("range", batch ? "batch_area" : "network_area"),
                text("read_terrain"));
    }

    private static RoadLoadingPanel paths(InitialGenerationProgressSnapshot s, boolean exact) {
        int total = exact ? s.exactPathsTotal() : s.coarsePathsTotal();
        int done = exact ? s.exactPathsDone() : s.coarsePathsDone();
        int network = s.work().planned();
        Row comparison = network == 0 ? row("network", "counting")
                : row("network", s.work().spawnPriority() ? "compare_first" : "compare", number(network), number(total));
        return new RoadLoadingPanel(text(exact ? "exact_paths" : "paths"), count("round", done, total),
                remaining(done, total), comparison, row("basis", "criteria"), text("op.computing_coarse_paths"));
    }

    private static Component remaining(int done, int total) {
        return total > 0 ? text("remaining", number(Math.max(0, total - done))) : text("counting");
    }

    /** 首轮只按原连接计数。全网首轮收齐后统一局修，同一路的细网格重试沿用原编号。 */
    private static RoadLoadingPanel routes(InitialGenerationProgressSnapshot s) {
        return switch (s.work().phase()) {
            case ORIGINAL -> original(s);
            case LOCAL_REPAIR -> followUp(s, true);
            case CANDIDATE -> followUp(s, false);
        };
    }

    private static RoadLoadingPanel original(InitialGenerationProgressSnapshot s) {
        var work = s.work();
        var network = s.networkRoutes();
        var original = s.originalRoutes();
        if ("sampling_coarse_tiles".equals(s.currentOperation())) return terrain(s, false, true);
        if ("computing_coarse_paths".equals(s.currentOperation())) return paths(s, false);
        int waiting = Math.max(0, network.total() - work.firstProcessed() - original.generating());
        return new RoadLoadingPanel(text("original"), count("first", work.firstProcessed(), network.total()),
                remaining(work.firstProcessed(), network.total()),
                row("scheduling", work.spawnPriority() ? "priority_batch" : "batch_progress",
                        original.generating(), number(waiting)),
                currentRoute(s), currentOperation(s, "op.generating"));
    }

    private static RoadLoadingPanel followUp(InitialGenerationProgressSnapshot s, boolean local) {
        var work = s.work();
        var network = s.networkRoutes();
        var phase = local ? s.localRepairRoutes() : s.candidateRoutes();
        Row details = local ? row("originals", "transferred", number(work.firstProcessed()), number(network.total()),
                number(phase.total())) : networkSummary(s);
        return new RoadLoadingPanel(text(local ? "repair" : "alternatives"),
                count("batch_done", work.batchProcessed(), phase.total()), remaining(work.batchProcessed(), phase.total()),
                details, currentRoute(s), currentOperation(s, local ? "fix_approach" : "op.checking_attachment_approaches"));
    }

    /** 操作与用时取自同一个在途任务，避免把另一条路刚发来的心跳配给当前编号。 */
    private static Component currentOperation(InitialGenerationProgressSnapshot s, String fallback) {
        var task = s.work().current();
        return LoadingOverlayText.operation(task == null ? s.currentOperation() : task.state(), fallback);
    }

    private static Row currentRoute(InitialGenerationProgressSnapshot s) {
        var task = s.work().current();
        if (task != null) return row("route", "running", number(task.ordinal()), clock(task.elapsedMs()));
        return row("route", "handoff");
    }

    private static Row networkSummary(InitialGenerationProgressSnapshot s) {
        var network = s.networkRoutes();
        return row("network", "published", number(network.total()), number(network.completed() + network.protectedGaps()));
    }

    private static RoadLoadingPanel post(InitialGenerationProgressSnapshot s) {
        var work = s.work();
        var network = s.networkRoutes();
        int total = s.constructionChunksTotal(); // 该历史字段在合路和终验阶段按路线计量。
        int checked = s.constructionChunksDone();
        if ("merging_final_network".equals(work.postStep())) {
            var local = s.localRepairRoutes();
            return new RoadLoadingPanel(text("merge"), text("in_batch", number(total)),
                    work.mergeCandidates() < 0 ? text("choosing") : text("need_merge", number(work.mergeCandidates())),
                    row("originals", "first_result", number(work.firstProcessed()), number(network.total()),
                            number(local.total() - local.pending() - local.generating())),
                    row("merge_scope", "neighbors"), text("op.merging_final_network"));
        }
        if ("processing_final_roads".equals(work.postStep())) {
            return new RoadLoadingPanel(text("validate"), count("checked", checked, total), remaining(checked, total),
                    networkSummary(s), currentRoute(s), currentOperation(s, "op.processing_final_roads"));
        }
        boolean queued = work.queuedChunks() >= 0;
        boolean hasLoss = network.failed() > 0 || network.filtered() > 0;
        boolean summary = queued || hasLoss;
        String heading = queued ? "finished" : "saving";
        return new RoadLoadingPanel(text(heading),
                count(hasLoss ? "processed" : "saved", network.processed(), network.total()),
                text("remaining", number(network.pending())),
                summary ? row("outcome", "results", number(network.completed()), number(network.protectedGaps()),
                        number(network.failed()), number(network.filtered())) : row("batch", "validated", number(checked)),
                queued ? row("queue", "queued", number(work.queuedChunks())) : row("contents", "save_plan"),
                text(queued ? "enter" : "op.saving_final_network"));
    }

    public static Row sampling(InitialGenerationProgressSnapshot s) {
        var mode = s.samplingMode().isBlank() ? text("choosing_mode")
                : Component.translatable("config.roadweaver.terrain_sampling_mode.option." + s.samplingMode().toLowerCase(Locale.ROOT));
        boolean stepping = s.currentSamplingStep() > 0 && switch (s.stage()) {
            case POST_PROCESSING, FINISHED, EXACT_SAMPLING -> false;
            default -> true;
        };
        return stepping ? row("sampling", "step", mode, s.currentSamplingStep()) : new Row(text("sampling"), mode);
    }

    public static Row backend(InitialGenerationProgressSnapshot s) {
        if ("OPENCL".equals(s.backend())) return row("backend", "opencl", s.deviceName());
        if ("CPU".equals(s.backend())) return row("backend", "cpu", s.initialThreads());
        return row("backend", "choosing_backend");
    }
}
