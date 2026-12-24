/* 文件职责：以常显详情卡片渲染初始道路生成的阶段、设备与实时吞吐信息。 */
package net.shiroha233.roadweaver.client.loading;

import net.minecraft.world.level.Level;
import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.client.tips.LoadingTipsRenderer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot.RoutePhaseProgress;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessionSnapshot;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;

import java.util.Locale;

/** 世界创建期间按进度快照绘制道路、已访问阶段和当前任务详情。 */
public final class LoadingGenerationOverlayRenderer {
    private static final int CARD_PADDING = 10;
    private static final int LINE = 12;
    // 不透明底色遮住原版中央百分比，避免同时显示两套进度。
    private static final int CARD_BG = 0xFF10131A;
    private static final int CARD_BORDER = 0xFF404B5A;
    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_SECONDARY = 0xFFB7C0CC;
    private static final int TEXT_MUTED = 0xFF8D97A6;
    private static final int TEXT_ACCENT = 0xFF8CE0FF;
    private static final int TEXT_FALLBACK = 0xFFFFB86B;
    private static final int THEME = 0xFFD8C9A0;          // 沙白色
    private static final int THEME_DIM = 0xFF6E6450;      // 未点亮的线稿
    private static final int STEP_DONE = 0xFF7FD07F;
    private static final int STEP_PENDING = 0xFF5A6472;
    private static final int BAND_BG = 0xFF101622;
    private static final int ROAD_LIT = 0xFFF0E6CC;
    private static final int DOT_LIT = 0xFFFFF3C0;
    private static final int ROADBED = 0xFF3A3830;        // 路基（暗）
    private static final int ROADBED_LIT = 0xFF4A463A;    // 已铺段
    private static final int RUT = 0xFF2E2C26;            // 车辙
    private static final int GRASS_DIM = 0xFF2A3328;      // 路旁草丛（暗）
    private static final int GRASS_LIT = 0xFF5A7A4C;      // 路旁草丛（亮）
    private static final int BUSH_DIM = 0xFF242E22;       // 灌木（暗）
    private static final int BUSH_LIT = 0xFF4E7040;       // 灌木（亮）
    private static final int TREE_DIM = 0xFF242C22;       // 树影（暗）
    private static final int TREE_LIT = 0xFF4C6A40;       // 树影（亮）
    private static final int TREE_HI = 0xFF5E7F50;        // 树冠亮部
    private static final int TRUNK = 0xFF3A2E22;          // 树干
    private static final int POST = 0xFF6A6252;           // 路标
    private static final int CART = 0xFFFFF3C0;           // 行进小车

    private LoadingGenerationOverlayRenderer() {
    }

    public static void render(GuiGraphics graphics) {
        LoadingTipsRenderer.render(graphics);

        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;

        ModConfig config = ConfigService.get();
        if (config != null && !config.loadingProgressEnabled()) return;
        if (!InitialGenManager.isActive()) return;

        InitialGenerationProgressSnapshot snapshot = InitialGenManager.getProgressSnapshot();
        if (!snapshot.active()) return;

        Font font = mc.font;
        int sw = mc.getWindow().getGuiScaledWidth();
        int sh = mc.getWindow().getGuiScaledHeight();
        // 布局与绘制使用同一份采样会话，回退原因不能在算高度后再换来源。
        TerrainSamplingSessionSnapshot session = samplingSession(mc, config);
        String fallbackReason = session.hasFallbackReason() ? session.fallbackReason() : snapshot.fallbackReason();
        int detailLines = LoadingOverlayText.detailLineCount(snapshot.stage(), fallbackReason);
        LoadingCardLayout layout = LoadingCardLayout.fit(sw, sh, 360, detailLines);
        int cardWidth = layout.width();
        int innerWidth = cardWidth - CARD_PADDING * 2;
        int bandHeight = layout.bandHeight();
        int cardHeight = layout.height();
        graphics.pose().pushPose();
        graphics.pose().translate(layout.x(), layout.y(), 0);
        graphics.pose().scale(layout.scale(), layout.scale(), 1F);
        int left = 0;
        int top = 0;
        int right = left + cardWidth;
        int bottom = top + cardHeight;
        int x = left + CARD_PADDING;
        int y = top + CARD_PADDING;

        graphics.fill(left, top, right, bottom, CARD_BG);
        graphics.fill(left, top, right, top + 1, CARD_BORDER);
        graphics.fill(left, bottom - 1, right, bottom, CARD_BORDER);
        graphics.fill(left, top, left + 1, bottom, CARD_BORDER);
        graphics.fill(right - 1, top, right, bottom, CARD_BORDER);

        // 标题行：主题点 + 标题 + 当前阶段 + 总进度%。
        drawDot(graphics, x + 3, y + 4, 3, THEME);
        Component title = Component.translatable("gui.roadweaver.initgen.title");
        graphics.drawString(font, title, x + 10, y, TEXT_PRIMARY, false);
        String pct = snapshot.overallPercent() + "%";
        graphics.drawString(font, pct, right - CARD_PADDING - font.width(pct), y, THEME, false);
        Component stage = Component.translatable(snapshot.stageLabel());
        // 真实扩域允许重算，但必须告诉玩家这是第几轮。
        if (snapshot.planningRound() > 0 && snapshot.stage().basePercent() < 60) {
            stage = stage.copy().append(Component.translatable("gui.roadweaver.initgen.round", snapshot.planningRound()));
        }
        int stageX = x + 10 + font.width(title) + 8;
        drawFitted(graphics, font, stage, stageX, y,
                Math.max(0, right - CARD_PADDING - font.width(pct) - 6 - stageX), TEXT_ACCENT);

        y += LINE;
        drawBand(graphics, x, y, innerWidth, bandHeight, snapshot);

        y += bandHeight + 6;
        drawStepper(graphics, x, y, innerWidth, snapshot);

        y += LINE + 4;
        String sub = snapshot.subProgressLabel();
        Component status = sub.isBlank()
                ? Component.translatable(snapshot.stageLabel())
                : Component.translatable(snapshot.stageLabel()).append("  " + sub);
        drawFitted(graphics, font, status, x, y, innerWidth, TEXT_SECONDARY);

        y += LINE;
        drawFitted(graphics, font, etaLine(snapshot), x, y, innerWidth, TEXT_MUTED);

        y += LINE + 4;
        drawDetail(graphics, font, snapshot, session, fallbackReason, x, y, innerWidth);
        graphics.pose().popPose();
    }

    /** 先铺完整暗色背景，再按总进度点亮路肩和路面，最后绘制小车。 */
    private static void drawBand(GuiGraphics graphics, int x, int y, int width, int height,
                                 InitialGenerationProgressSnapshot snapshot) {
        graphics.fill(x, y, x + width, y + height, BAND_BG);
        int roadY = y + height / 2;
        int litWidth = Math.round(width * snapshot.overallPercent() / 100.0F);

        drawVerge(graphics, x, roadY, width, false);
        drawVerge(graphics, x, roadY, Math.min(width, litWidth), true);

        // 路基：整条暗色路面，已铺段稍亮。
        graphics.fill(x, roadY - 8, x + width, roadY + 8, ROADBED);
        graphics.fill(x, roadY - 8, x + litWidth, roadY + 8, ROADBED_LIT);
        // 车辙：已铺段上两条平行的浅痕。
        graphics.fill(x, roadY - 5, x + litWidth, roadY - 4, RUT);
        graphics.fill(x, roadY + 4, x + litWidth, roadY + 5, RUT);
        // 车道虚线：亮色的中央分隔虚线，只在已点亮的左段内绘制。
        for (int i = 0; i < litWidth; i += 12) {
            graphics.fill(x + i, roadY - 1, Math.min(x + width, x + i + 6), roadY + 1, ROAD_LIT);
        }
        // 上下两条路缘线覆盖整条道路。
        graphics.fill(x, roadY - 9, x + width, roadY - 8, THEME_DIM);
        graphics.fill(x, roadY + 8, x + width, roadY + 9, THEME_DIM);
        // 行进小车：总进度的位置，一辆带轮的小车剪影在已铺段尽头前行。
        drawCart(graphics, x + Math.min(litWidth, width - 9), roadY);
    }

    /** 路两侧的灌木、草丛、树影与路标；{@code lit} 决定用亮色还是暗色，对应已铺/未铺段。 */
    private static void drawVerge(GuiGraphics graphics, int x, int roadY, int length, boolean lit) {
        int grass = lit ? GRASS_LIT : GRASS_DIM;
        int bush = lit ? BUSH_LIT : BUSH_DIM;
        int tree = lit ? TREE_LIT : TREE_DIM;
        int treeHi = lit ? TREE_HI : TREE_DIM;
        for (int i = 0; i < length; i++) {
            // 上侧草丛高度循环变化，下侧沿路缘画一格草带。
            int g = i % 6;
            graphics.fill(x + i, roadY - 11 - g, x + i + 1, roadY - 10, grass);
            graphics.fill(x + i, roadY + 10, x + i + 1, roadY + 11, grass);
            // 灌木：比草丛大的一团，错落分布。
            if ((i % 23) == 4) {
                drawBush(graphics, x + i, roadY - 12, bush, true);
            }
            if ((i % 29) == 12) {
                drawBush(graphics, x + i, roadY + 12, bush, false);
            }
            // 稀疏的分层树：每隔一段一棵，上侧一棵下侧错开一棵。
            if ((i % 41) == 0) {
                drawTree(graphics, x + i, roadY - 14, tree, treeHi, true);
            }
            if ((i % 59) == 24) {
                drawTree(graphics, x + i, roadY + 14, tree, treeHi, false);
            }
            // 路标：偶尔一根，立在路缘上方。
            if ((i % 97) == 30) {
                drawPost(graphics, x + i, roadY - 10);
            }
        }
    }

    /** 一团灌木：底部宽、顶部窄的圆头。{@code up} 为 true 长在路上方，false 倒挂下方。 */
    private static void drawBush(GuiGraphics graphics, int cx, int edge, int color, boolean up) {
        int dir = up ? -1 : 1;
        graphics.fill(cx - 4, edge, cx + 5, edge + dir * 2, color);
        graphics.fill(cx - 3, edge + dir * 2, cx + 4, edge + dir * 3, color);
        graphics.fill(cx - 1, edge + dir * 3, cx + 2, edge + dir * 4, color);
    }

    /** 一棵分层树：一根树干加三层三角树冠，顶层带一点亮部。{@code up} 为 true 长在路上方。 */
    private static void drawTree(GuiGraphics graphics, int cx, int edge, int color, int hi, boolean up) {
        int dir = up ? -1 : 1;
        // 树干
        graphics.fill(cx, edge, cx + 2, edge + dir * 7, TRUNK);
        // 树冠：三层三角，顶层一点亮部
        int ty = edge + dir * 7;
        graphics.fill(cx - 4, ty, cx + 6, ty + dir * 2, color);
        graphics.fill(cx - 3, ty + dir * 2, cx + 5, ty + dir * 3, color);
        graphics.fill(cx - 1, ty + dir * 3, cx + 3, ty + dir * 5, hi);
    }

    /** 一根路标：一根立柱加一个小横牌。 */
    private static void drawPost(GuiGraphics graphics, int cx, int edge) {
        graphics.fill(cx, edge - 8, cx + 2, edge, POST);
        graphics.fill(cx, edge - 8, cx + 5, edge - 6, POST);
    }

    /** 行进小车：一个车厢两个轮加一根车辕，在已铺段尽头标记"铺到这里了"。 */
    private static void drawCart(GuiGraphics graphics, int cx, int roadY) {
        long t = System.currentTimeMillis() / 200L;
        int body = (t % 2L) == 0L ? CART : ROAD_LIT;
        int top = roadY - 9;
        // 车厢
        graphics.fill(cx, top, cx + 9, top + 4, body);
        // 车辕（向右伸出）
        graphics.fill(cx + 9, top + 2, cx + 11, top + 3, body);
        // 两个轮
        graphics.fill(cx + 1, top + 4, cx + 3, top + 6, body);
        graphics.fill(cx + 6, top + 4, cx + 8, top + 6, body);
    }

    /** 节点来自实际经过的分支和后续公共阶段。 */
    private static void drawStepper(GuiGraphics graphics, int x, int y, int width,
                                    InitialGenerationProgressSnapshot snapshot) {
        var stages = LoadingOverlayText.displayStages(snapshot.visitedStages());
        int count = stages.size();
        int activeOrdinal = stages.indexOf(snapshot.stage());
        int step = count > 1 ? width / (count - 1) : width;
        int lineY = y + 5;
        graphics.fill(x, lineY, x + width, lineY + 1, STEP_PENDING);
        int litX = x + Math.round(width * snapshot.overallPercent() / 100.0F);
        graphics.fill(x, lineY, Math.min(x + width, litX), lineY + 1, THEME);
        for (int i = 0; i < count; i++) {
            int cx = x + i * step;
            if (i < activeOrdinal) {
                drawCheck(graphics, cx, lineY, STEP_DONE);
            } else if (i == activeOrdinal) {
                drawPulse(graphics, cx, lineY, THEME);
            } else {
                drawHollow(graphics, cx, lineY, STEP_PENDING);
            }
        }
    }

    /** 固定八行详情，按阶段和回退原因追加诊断行。行数与 {@link LoadingOverlayText#detailLineCount} 对齐。 */
    private static void drawDetail(GuiGraphics graphics, Font font,
                                  InitialGenerationProgressSnapshot snapshot,
                                  TerrainSamplingSessionSnapshot samplingSession, String fallbackReason,
                                  int x, int y, int width) {
        boolean showFallback = fallbackReason != null && !fallbackReason.isBlank();
        boolean showDebug = snapshot.stage() == InitialGenerationStage.ROAD_GENERATION
                || snapshot.stage() == InitialGenerationStage.POST_PROCESSING;

        drawFitted(graphics, font, stageSummary(snapshot), x, y, width, TEXT_SECONDARY);

        y += LINE;
        drawFitted(graphics, font, routePhaseLine(
                "gui.roadweaver.initgen.route_original", snapshot.originalRoutes()), x, y, width, TEXT_SECONDARY);
        y += LINE;
        drawFitted(graphics, font, routePhaseLine(
                "gui.roadweaver.initgen.route_local", snapshot.localRepairRoutes()), x, y, width, TEXT_SECONDARY);

        y += LINE;
        drawFitted(graphics, font, Component.translatable(
                "gui.roadweaver.initgen.sampling_modes",
                samplingModeLabel(samplingSession.configuredMode()),
                samplingModeLabel(samplingSession.effectiveMode())), x, y, width, TEXT_MUTED);

        y += LINE;
        drawFitted(graphics, font, Component.translatable(
                "gui.roadweaver.initgen.sampling_step",
                snapshot.currentSamplingStep() > 0 ? snapshot.currentSamplingStep() : "-"), x, y, width, TEXT_MUTED);

        y += LINE;
        drawFitted(graphics, font, Component.translatable(
                "gui.roadweaver.initgen.device",
                printable(snapshot.backend()), printableDevice(snapshot),
                printable(snapshot.devicePreference())), x, y, width, TEXT_MUTED);

        y += LINE;
        drawFitted(graphics, font, stageDetail(snapshot), x, y, width, TEXT_MUTED);
        y += LINE;
        drawFitted(graphics, font, stageThroughput(snapshot), x, y, width, TEXT_MUTED);

        if (showDebug) {
            y += LINE;
            drawFitted(graphics, font, Component.translatable(
                    "gui.roadweaver.initgen.debug",
                    snapshot.terrainCacheHitPercent(),
                    String.format(Locale.ROOT, "%.0f", snapshot.terrainNoiseSamplesPerSec()),
                    snapshot.terrainNoiseSamplesTotal()), x, y, width, TEXT_MUTED);
            y += LINE;
            drawFitted(graphics, font, Component.translatable(
                    "gui.roadweaver.initgen.debug2",
                    snapshot.accurateCacheHitPercent(),
                    String.format(Locale.ROOT, "%.0f", snapshot.accurateBaseHeightPerSec()),
                    snapshot.accurateBaseHeightTotal()), x, y, width, TEXT_MUTED);
        }

        if (showFallback) {
            y += LINE;
            drawFitted(graphics, font,
                    Component.translatable("gui.roadweaver.initgen.fallback", fallbackReason),
                    x, y, width, TEXT_FALLBACK);
        }
    }

    private static Component stageSummary(InitialGenerationProgressSnapshot snapshot) {
        return switch (snapshot.stage()) {
            case PLANNING -> Component.translatable(
                    "gui.roadweaver.initgen.planning_summary",
                    snapshot.planningTilesDone(), snapshot.planningTilesTotal(),
                    snapshot.planningStartsDone(), snapshot.planningStartsTotal(),
                    snapshot.planningEmptyStarts());
            case EXACT_SAMPLING -> Component.translatable(
                    "gui.roadweaver.initgen.exact_sampling_summary",
                    snapshot.samplesDone(), snapshot.samplesTotal());
            case EXACT_PATHING -> Component.translatable(
                    "gui.roadweaver.initgen.exact_paths",
                    snapshot.exactPathsDone(), snapshot.exactPathsTotal());
            case COARSE_SAMPLING -> Component.translatable(
                    "gui.roadweaver.initgen.coarse_sampling_summary",
                    snapshot.tilesLoaded(), snapshot.tilesTotal());
            case COARSE_PATHING -> Component.literal(snapshot.subProgressLabel());
            case POST_PROCESSING -> Component.translatable(
                    "gui.roadweaver.initgen.construction_chunks",
                    snapshot.constructionChunksDone(), snapshot.constructionChunksTotal());
            case ROAD_GENERATION, FINISHED -> Component.translatable(
                    "gui.roadweaver.initgen.route_stage_operation",
                    Component.literal(operationLabel(snapshot.currentOperation())));
        };
    }

    private static Component stageDetail(InitialGenerationProgressSnapshot snapshot) {
        return switch (snapshot.stage()) {
            case PLANNING -> Component.translatable(
                    "gui.roadweaver.initgen.planning_detail",
                    snapshot.planningStartsDone(), snapshot.planningStartsTotal(), snapshot.activeWorkers());
            case EXACT_SAMPLING -> Component.translatable(
                    "gui.roadweaver.initgen.exact_batch",
                    snapshot.lastBatchSamples(), snapshot.lastBatchMillis(), exactBatchRate(snapshot));
            case EXACT_PATHING -> Component.translatable(
                    "gui.roadweaver.initgen.exact_paths",
                    snapshot.exactPathsDone(), snapshot.exactPathsTotal());
            case POST_PROCESSING -> Component.translatable(
                    "gui.roadweaver.initgen.construction_chunks",
                    snapshot.constructionChunksDone(), snapshot.constructionChunksTotal());
            default -> Component.translatable(
                    "gui.roadweaver.initgen.tiles",
                    snapshot.tilesLoaded(), snapshot.tilesTotal(), snapshot.tilesFromMemory(),
                    snapshot.tilesFromDisk(), snapshot.tilesSampled());
        };
    }

    private static Component stageThroughput(InitialGenerationProgressSnapshot snapshot) {
        return switch (snapshot.stage()) {
            case PLANNING -> Component.translatable(
                    "gui.roadweaver.initgen.planning_operation", operationLabel(snapshot.currentOperation()));
            case EXACT_SAMPLING -> Component.translatable(
                    "gui.roadweaver.initgen.exact_throughput",
                    snapshot.samplesDone(), snapshot.samplesTotal(),
                    String.format(Locale.ROOT, "%.0f", snapshot.samplesPerSecond()), exactSamplingEta(snapshot));
            case EXACT_PATHING -> Component.translatable(
                    "gui.roadweaver.initgen.exact_paths_remaining",
                    Math.max(0, snapshot.exactPathsTotal() - snapshot.exactPathsDone()), snapshot.stagePercent());
            case POST_PROCESSING -> Component.translatable(
                    "gui.roadweaver.initgen.construction_remaining",
                    Math.max(0, snapshot.constructionChunksTotal() - snapshot.constructionChunksDone()),
                    snapshot.stagePercent());
            default -> Component.translatable(
                    "gui.roadweaver.initgen.throughput",
                    snapshot.lastBatchSamples(),
                    String.format(Locale.ROOT, "%.0f", snapshot.samplesPerSecond()),
                    snapshot.initialThreads(), snapshot.activeWorkers());
        };
    }

    private static Component etaLine(InitialGenerationProgressSnapshot snapshot) {
        return LoadingOverlayText.etaLine(snapshot.elapsedMillis());
    }

    private static void drawCheck(GuiGraphics graphics, int cx, int cy, int color) {
        drawDot(graphics, cx, cy, 4, color);
        graphics.fill(cx - 1, cy, cx, cy + 2, 0xFF0E2A14);
        graphics.fill(cx, cy + 1, cx + 2, cy - 1, 0xFF0E2A14);
    }

    private static void drawPulse(GuiGraphics graphics, int cx, int cy, int color) {
        long t = System.currentTimeMillis() / 240L;
        int ring = (t % 2L) == 0L ? color : DOT_LIT;
        drawRing(graphics, cx, cy, 4, ring);
        drawDot(graphics, cx, cy, 2, color);
    }

    private static void drawHollow(GuiGraphics graphics, int cx, int cy, int color) {
        drawRing(graphics, cx, cy, 3, color);
    }

    private static void drawDot(GuiGraphics graphics, int cx, int cy, int radius, int color) {
        graphics.fill(cx - radius, cy - radius + 1, cx + radius, cy + radius - 1, color);
        graphics.fill(cx - radius + 1, cy - radius, cx + radius - 1, cy + radius, color);
    }

    private static void drawRing(GuiGraphics graphics, int cx, int cy, int radius, int color) {
        graphics.fill(cx - radius, cy - radius + 1, cx - radius + 1, cy + radius - 1, color);
        graphics.fill(cx + radius - 1, cy - radius + 1, cx + radius, cy + radius - 1, color);
        graphics.fill(cx - radius + 1, cy - radius, cx + radius - 1, cy - radius + 1, color);
        graphics.fill(cx - radius + 1, cy + radius - 1, cx + radius - 1, cy + radius, color);
    }

    private static TerrainSamplingSessionSnapshot samplingSession(Minecraft minecraft, ModConfig config) {
        MinecraftServer server = minecraft.getSingleplayerServer();
        if (server != null) {
            ServerLevel level = server.getLevel(Level.OVERWORLD);
            if (level != null) return TerrainSamplingSessions.forLevel(level).snapshot();
        }
        var configured = config == null ? null : config.planning().terrainSamplingMode();
        return new TerrainSamplingSessionSnapshot(configured, configured, "", "", "");
    }

    private static Component samplingModeLabel(TerrainSamplingMode mode) {
        return LoadingOverlayText.samplingModeLabel(mode);
    }

    private static void drawFitted(GuiGraphics graphics, Font font, Component text,
                                   int x, int y, int maxWidth, int color) {
        String raw = text.getString();
        if (font.width(raw) <= maxWidth) {
            graphics.drawString(font, raw, x, y, color, false);
            return;
        }
        int suffixWidth = font.width("...");
        String clipped = font.plainSubstrByWidth(raw, Math.max(0, maxWidth - suffixWidth));
        graphics.drawString(font, clipped + "...", x, y, color, false);
    }

    private static Component routePhaseLine(String key, RoutePhaseProgress progress) {
        return LoadingOverlayText.routePhaseLine(key, progress);
    }

    private static String operationLabel(String operation) {
        return LoadingOverlayText.operationLabel(operation);
    }

    private static String printable(String value) {
        return LoadingOverlayText.printable(value);
    }

    private static String printableDevice(InitialGenerationProgressSnapshot snapshot) {
        return LoadingOverlayText.printableDevice(snapshot.deviceName(), snapshot.backend());
    }

    private static String exactSamplingEta(InitialGenerationProgressSnapshot snapshot) {
        return LoadingOverlayText.exactSamplingEta(
                snapshot.samplesPerSecond(), snapshot.samplesTotal(), snapshot.samplesDone());
    }

    private static String exactBatchRate(InitialGenerationProgressSnapshot snapshot) {
        return LoadingOverlayText.exactBatchRate(
                snapshot.lastBatchSamples(), snapshot.lastBatchMillis());
    }

}
