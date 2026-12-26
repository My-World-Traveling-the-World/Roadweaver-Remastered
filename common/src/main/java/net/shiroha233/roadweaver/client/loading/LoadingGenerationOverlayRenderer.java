/* 文件职责：绘制开局道路的阶段、原路线计数与处理结果。 */
package net.shiroha233.roadweaver.client.loading;

import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.shiroha233.roadweaver.client.tips.LoadingTipsRenderer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;

/** 世界创建期间按进度快照绘制道路、已访问阶段和当前任务详情。 */
public final class LoadingGenerationOverlayRenderer {
    private static final int CARD_PADDING = 10;
    private static final int LINE = 12;
    private static final int CARD_BG = 0xFF10131A;
    private static final int CARD_BORDER = 0xFF404B5A;
    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_SECONDARY = 0xFFB7C0CC;
    private static final int TEXT_MUTED = 0xFF8D97A6;
    private static final int TEXT_ACCENT = 0xFF8CE0FF;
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
    private static final int CART = 0xFFFFF3C0;           // 行进小车

    private LoadingGenerationOverlayRenderer() {
    }

    /** 原版区块进度与道路卡片共用此显示条件。 */
    public static boolean isOverlayActive() {
        if (!InitialGenManager.isActive()) return false;
        ModConfig config = ConfigService.get();
        return config == null || config.loadingProgressEnabled();
    }

    public static void render(GuiGraphics graphics) {
        LoadingTipsRenderer.render(graphics);

        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;

        if (!isOverlayActive()) return;

        InitialGenerationProgressSnapshot snapshot = InitialGenManager.getProgressSnapshot();
        if (!snapshot.active()) return;

        Font font = mc.font;
        int sw = mc.getWindow().getGuiScaledWidth();
        int sh = mc.getWindow().getGuiScaledHeight();
        var outcome = outcomeLine(snapshot.networkRoutes());
        int detailLines = outcome == null ? 1 : 2;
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
        drawFitted(graphics, font, progressLine(snapshot), x, y, innerWidth, TEXT_PRIMARY);

        y += LINE;
        drawFitted(graphics, font, LoadingOverlayText.etaLine(snapshot.elapsedMillis()), x, y, innerWidth, TEXT_MUTED);

        y += LINE + 4;
        drawFitted(graphics, font, stageSummary(snapshot), x, y, innerWidth, TEXT_SECONDARY);
        if (outcome != null) {
            drawFitted(graphics, font, outcome, x, y + LINE, innerWidth, TEXT_SECONDARY);
        }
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

    private static LoadingRoadside dimRoadside, litRoadside;

    /** 图案只在宽度或整数进度变化时重建，动态小车仍逐帧绘制。 */
    private static void drawVerge(GuiGraphics graphics, int x, int roadY, int length, boolean lit) {
        LoadingRoadside roadside = lit ? litRoadside : dimRoadside;
        if (roadside == null || !roadside.matches(length, lit)) {
            roadside = new LoadingRoadside(length, lit);
            if (lit) litRoadside = roadside;
            else dimRoadside = roadside;
        }
        roadside.draw((left, top, right, bottom, color) ->
                graphics.fill(x + left, roadY + top, x + right, roadY + bottom, color));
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
            case COARSE_PATHING -> operationLine(snapshot);
            case POST_PROCESSING -> Component.translatable(
                    "gui.roadweaver.initgen.construction_chunks",
                    snapshot.constructionChunksDone(), snapshot.constructionChunksTotal());
            case ROAD_GENERATION, FINISHED -> operationLine(snapshot);
        };
    }

    private static Component operationLine(InitialGenerationProgressSnapshot snapshot) {
        var longest = InitialGenManager.longestRunningRoute();
        String state = longest == null ? snapshot.currentOperation() : longest.state();
        String operation = LoadingOverlayText.operationLabel(state);
        Component label = operation.equals(state) || "-".equals(operation)
                ? Component.translatable(snapshot.stageLabel()) : Component.literal(operation);
        if (longest == null) return label;
        return Component.translatable("gui.roadweaver.initgen.longest_route", longest.ordinal(),
                LoadingOverlayText.formatDuration(longest.elapsedMs()), label);
    }

    /** 每条原路线只计一次，重试和候补沿用该路线的计数。 */
    static Component progressLine(InitialGenerationProgressSnapshot snapshot) {
        var network = snapshot.networkRoutes();
        if (network.total() == 0 && snapshot.stage().basePercent() < InitialGenerationStage.ROAD_GENERATION.basePercent()) {
            return Component.translatable("gui.roadweaver.initgen.network_counting");
        }
        return Component.translatable("gui.roadweaver.initgen.network_progress",
                network.total(), network.processed(), network.pending());
    }

    static Component outcomeLine(InitialGenerationProgressSnapshot.NetworkProgress network) {
        if (network.processed() == network.completed()) return null;
        return Component.translatable("gui.roadweaver.initgen.network_outcomes",
                network.completed(), network.protectedGaps(), network.failed(), network.filtered());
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
}
