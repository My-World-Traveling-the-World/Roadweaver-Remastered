/* 文件职责：清出路面上方的净空，同时不漏出一根未受控的落沙柱。
 *
 * 「落沙柱」是这里的核心风险：直接往上挖到空气会切断沙砾的支撑链，
 * 于是整列沙砾在玩家靠近时连锁下落 —— 必须在挖通之前先判定并处理。
 */
package net.shiroha233.roadweaver.decoration.system;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.IntFunction;


/** 清理道路净空时检查上方落块，避免挖开后落块重新堵路。 */
public final class AboveColumnClearer {
    /** 桥段凸起削平的最大高度，限制向山体上方扩挖。 */
    private static final int MAX_BUMP_CUT = RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH;
    public static final int MAX_FALLING_SCAN = 128;
    static final int MAX_SURFACE_CLUTTER_SCAN = 16;
    private static final Predicate<BlockPos> ALLOW_NONE = ignored -> false;

    private AboveColumnClearer() {}

    /** 一站共用净空高度和洞身角色。明挖洞口沿用隧道高度，清理范围按地表处理。 */
    public record PavingClearance(ModConfig config, RoadData road, int height,
            boolean stabilizeFallingCap, boolean tunnelBody) {
        /** 既有铺面只清净空，新铺地表才按配置处理落块和凸起。洞身始终保留顶板。 */
        public void clear(WorldGenLevel world, BlockPos surface, boolean newlyPaved) {
            if (tunnelBody) {
                clearTunnelBoreHeadroom(world, surface, config, road, height);
            } else {
                clearAboveColumn(world, surface, config, road, height,
                        newlyPaved && stabilizeFallingCap, newlyPaved);
            }
        }
    }

    public record ClearanceCheck(boolean ready, String reason, BlockPos position) {
        private static ClearanceCheck success() {
            return new ClearanceCheck(true, "ready", null);
        }

        private static ClearanceCheck failure(String reason, BlockPos position) {
            return new ClearanceCheck(false, reason, position);
        }
    }

    public record FallingCapGeometry(boolean complete,
                                     String reason,
                                     BlockPos position,
                                     List<BlockPos> removals) {
        public FallingCapGeometry {
            removals = removals == null || removals.isEmpty() ? List.of() : List.copyOf(removals);
        }

        private static FallingCapGeometry complete(List<BlockPos> removals) {
            return new FallingCapGeometry(true, "ready", null, removals);
        }

        private static FallingCapGeometry incomplete(String reason, BlockPos position,
                                                     List<BlockPos> removals) {
            return new FallingCapGeometry(false, reason, position, removals);
        }
    }

    public static void clearAboveColumn(WorldGenLevel world, BlockPos surfacePos, ModConfig cfg) {
        // 地表和桥面共用较高的净空。水下转洞开关只参与选线。
        int maxH = cfg == null ? 3 : Math.clamp(Math.max(cfg.roadClearHeight(), cfg.tunnelClearHeight()), 1, 16);
        clearAboveColumn(world, surfacePos, cfg, null, maxH);
        // 地表段「凸起削平」—— 台地/小突起比净空高时，净空清不透（10 格台地只能清 5 格），
        // 会在两侧留下断头路。这里把高于路面的那一段直接削到与路面齐平（留 0 格），上限 MAX_BUMP_CUT。
        // 隧道不走这里：RoadTunnelBuilder 只用 checkAboveColumnExact / stabilizeFallingCap，
        // 从不调用本重载，所以不会把隧道打穿成天窗。
        flattenBumpsAboveSurface(world, surfacePos, cfg);
    }

    /**
     * 把某一列「高于给定高度」的地形整段削平（只向上削，绝不向下挖）。
     * {@code groundTop <= surfaceY} 时循环不执行 ⇒ 平地/水面/谷底完全不受影响。
     *
     * @return 实际削掉的方块数
     */
    private static int flattenBumpsAboveSurface(WorldGenLevel world, BlockPos surfacePos,
                                                ModConfig cfg) {
        if (world == null || surfacePos == null) return 0;
        // 凸起削平受独立配置控制。
        if (!bumpCutEnabled(cfg)) return 0;
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CLEAR,
                surfacePos.getX(), surfacePos.getY(), surfacePos.getZ())) return 0;
        int maxCut = bumpCutMaxBlocks(cfg);
        if (maxCut <= 0) return 0;
        // 只用非 _WG 的 MOTION_BLOCKING_NO_LEAVES。
        // ① 正确性：_WG 是 worldgen 专用"粗"高度图，它在 TOP_LAYER_MODIFICATION 阶段是否已随
        //    setBlock 刷新，无法在本仓内取证；MOTION_BLOCKING_NO_LEAVES 从 FEATURES 起就随每次
        //    setBlock 更新，是"当前时刻"的高度图 ⇒ 不依赖未验证的假设。
        // ② 语义更好：它排除树叶 ⇒ 树冠不会被当成"地形凸起"去削。
        // ③ 性能：每列 heightmap 查询 10 次 → 5 次（自身 1 + 4 邻域各 1）；getHeight 是 heightmap
        //    数组 O(1) 读，不是逐列扫方块。
        int groundTop = world.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                surfacePos.getX(), surfacePos.getZ());
        int rise = groundTop - surfacePos.getY();
        // 闸门①：超过单列上限 ⇒ 不削。这不是"小突起"，是山坡——交给 span 判定/隧道逻辑。
        if (rise <= 0 || rise > maxCut) return 0;
        // 闸门②：局部高列占比超过 bumpCutMaxColumnRatio ⇒ 这一段整体在山里，整段不削。
        // 用"当前列的 4 邻域"当作"段"的廉价代理：孤立突起只有 0~1 个邻居比路面高，
        // 顺着山坡走则多半 ≥2 个。这样不需要段级上下文，也就不会把一段山路削成壕沟。
        int tall = 0;
        int neighbours = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            int nx = surfacePos.getX() + d[0];
            int nz = surfacePos.getZ() + d[1];
            int nTop = world.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, nx, nz);
            neighbours++;
            if (nTop - surfacePos.getY() > 0) tall++;
        }
        if (neighbours > 0 && tall / (double) neighbours > bumpCutMaxColumnRatio(cfg)) return 0;
        int cleared = 0;
        for (int y = surfacePos.getY(); y <= groundTop; y++) {
            BlockPos bump = new BlockPos(surfacePos.getX(), y, surfacePos.getZ());
            BlockState state = world.getBlockState(bump);
            if (state.isAir()) continue;
            if (isProtected(world, bump, null)) continue;
            world.setBlock(bump, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_NEIGHBORS | Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
            cleared++;
        }
        if (cleared > 0) stabilizeFallingCap(world, surfacePos, null, rise + 1);
        return cleared;
    }

    /** 缺少配置时使用既有默认值，正常配置由对应分组提供。 */
    private static boolean bumpCutEnabled(ModConfig cfg) {
        return cfg == null || cfg.roadAppearance().bumpCutEnabled() && cfg.roadAppearance().forcedClearProtected();
    }

    private static int bumpCutMaxBlocks(ModConfig cfg) {
        return cfg == null ? MAX_BUMP_CUT : Math.max(0, Math.min(MAX_BUMP_CUT, cfg.roadAppearance().bumpCutMaxBlocks()));
    }

    private static double bumpCutMaxColumnRatio(ModConfig cfg) {
        return cfg == null ? 0.5D : Math.max(0.0D, Math.min(1.0D, cfg.roadAppearance().bumpCutMaxColumnRatio()));
    }

    public static void clearAboveColumn(WorldGenLevel world, BlockPos surfacePos, ModConfig cfg,
            RoadData road, int requestedHeight) {
        clearAboveColumn(world, surfacePos, cfg, road, requestedHeight, false);
    }

    public static void clearAboveColumn(WorldGenLevel world, BlockPos surfacePos, ModConfig cfg,
            RoadData road, int requestedHeight, boolean stabilizeFallingCap) {
        clearAboveColumn(world, surfacePos, cfg, road, requestedHeight, stabilizeFallingCap, false);
    }

    /**
     * 与 6 参版本相同，但可显式要求「凸起削平」。
     *
     * <p>为什么要参数化：这个重载同时被 <b>地表铺路</b>（{@code RoadBlockPlacer}，需要削平台地）
     * 和 <b>桥面</b>（{@code BridgeBuilder}，桥段自己已经做过凸起削平）调用。桥那段再削一次既
     * 重复查 heightmap、又用不同参考高度重复 setBlock，所以由调用方显式声明，不靠默认值猜。</p>
     */
    public static void clearAboveColumn(WorldGenLevel world, BlockPos surfacePos, ModConfig cfg,
            RoadData road, int requestedHeight, boolean stabilizeFallingCap, boolean flattenBumps) {
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CLEAR, surfacePos.getX(), surfacePos.getY(), surfacePos.getZ())) return;
        int clearHeight = Math.max(1, Math.min(16, requestedHeight));
        ClearancePlan plan = planClearance(world, surfacePos, road, clearHeight, stabilizeFallingCap, ALLOW_NONE);
        if (!plan.check().ready()) return;

        removeTopDown(world, plan.capRemovals());
        clearNetCells(world, surfacePos, clearExtent(false, clearHeight));
        if (!stabilizeFallingCap) removeLegacyCapClutter(world, surfacePos.above(clearHeight), road);
        if (flattenBumps) flattenBumpsAboveSurface(world, surfacePos, cfg);
    }

    /**
     * 一列净空的「可清范围」契约。
     *
     * @param topDy           允许清到 {@code surfacePos.above(topDy)}（含）；0..topDy 才是净空本身
     * @param clearsAboveBore 是否允许<b>越过净空顶部</b>继续向上清（凸起削平 / 落方块封顶 /
     *                        顶层杂物）。隧道洞身段必须为 {@code false} —— 那里上方每一格岩体
     *                        都是隧道自己的顶板。
     */
    public record ClearExtent(int topDy, boolean clearsAboveBore) {
        public ClearExtent {
            topDy = Math.max(-1, Math.min(15, topDy));
        }
    }

    /**
     * 净空可清范围的唯一判定点。{@code tunnelBody=true} ⇒ 只清洞身净空、禁止任何
     * 越过洞顶的动作；否则与 0.9.064 完全一致（普通路段 / 洞口明挖段）。
     *
     * @param requestedHeight 请求净空（格），夹到 [1,16]
     */
    public static ClearExtent clearExtent(boolean tunnelBody, int requestedHeight) {
        int height = Math.max(1, Math.min(16, requestedHeight));
        return new ClearExtent(height - 1, !tunnelBody);
    }

    /**
     * 隧道<b>洞身段</b>专用 —— 只清洞身净空 {@code [surfacePos, surfacePos + clearHeight)}，
     * 一格都不向上多清。
     *
     * <p>为什么必须和地表路径分开：洞身站的岩体本身就是顶。7 参
     * {@link #clearAboveColumn(WorldGenLevel, BlockPos, ModConfig, RoadData, int, boolean, boolean)}
     * 除了清净空，还会调 {@link #flattenBumpsAboveSurface} 把「高于路面」的地形整段削到与路面齐平；
     * 洞身站照走这条路，就会把洞顶岩体一路削到地表，随后
     * {@link net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder} 量到
     * 「覆土 &lt; 1」而放弃封顶 —— 这正是「隧道没顶」。</p>
     *
     * @param requestedHeight 洞身净空（格），与 {@code RoadTunnelBuilder.clearHeight()} 同源
     * @return 实际清成空气的格数
     */
    public static int clearTunnelBoreHeadroom(WorldGenLevel world, BlockPos surfacePos,
                                              ModConfig cfg, RoadData road, int requestedHeight) {
        if (world == null || surfacePos == null) return 0;
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CLEAR,
                surfacePos.getX(), surfacePos.getY(), surfacePos.getZ())) return 0;
        ClearExtent extent = clearExtent(true, requestedHeight);
        // 契约守卫：洞身段永远不许向上清空。这里显式断言，改坏了立刻炸在本地而不是在山体里。
        if (extent.clearsAboveBore()) {
            throw new IllegalStateException("tunnel bore clear must never clear above the bore");
        }
        return clearNetCells(world, surfacePos, extent);
    }

    /** 把 {@link ClearExtent} 描述的那一串格子清成空气；洞身段与地表路径共用这一个循环。 */
    private static int clearNetCells(WorldGenLevel world, BlockPos surfacePos, ClearExtent extent) {
        // 洞身可直接清净空，未必经过地表预检。保护按实际写入格复核。
        return clearNetCells(world, surfacePos, extent,
                pos -> wallBlocks(pos) || SanctuaryRoadGuard.protects(world, pos));
    }

    /** 保护按实际写入高度逐格查询，未受保护的相邻净空继续清理。 */
    static int clearNetCells(WorldGenLevel world, BlockPos surfacePos, ClearExtent extent,
                             Predicate<BlockPos> wallProtection) {
        int cleared = 0;
        for (int i = 0; i <= extent.topDy(); i++) {
            BlockPos up = surfacePos.above(i);
            if (world.getBlockState(up).isAir() || wallProtection.test(up)) continue;
            world.setBlock(up, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_NEIGHBORS | Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
            cleared++;
        }
        return cleared;
    }

    /**
     * 桥面净空高度（格）。{@code bridge.clearHeight} 为 0 时跟随
     * {@code roadAppearance.tunnelClearHeight}（默认 5），夹到 [1,16]。
     */
    public static int bridgeHeadroom(ModConfig cfg) {
        int configured = cfg == null ? 0 : cfg.bridge().clearHeight();
        int fallback = cfg == null
                ? net.shiroha233.roadweaver.core.constants.RoadConstants.DEFAULT_TUNNEL_CLEAR_HEIGHT
                : cfg.tunnelClearHeight();
        return Math.max(1, Math.min(16, configured > 0 ? configured : fallback));
    }

    /** 先确认净空和削平都安全，再从顶上往下挖，避免先挖掉受保护方块的支撑。 */
    public static int clearForcedHeadroom(WorldGenLevel world, BlockPos surfacePos, RoadData road,
                                          int height) {
        if (world == null || surfacePos == null) return 0;
        List<BlockPos> removals = planBridgeColumn(world, surfacePos, road, Math.clamp(height, 1, 16), MAX_BUMP_CUT);
        return removals == null ? 0 : removeTopDown(world, removals);
    }

    /** 关闭额外整坡仍需清理必需净空，否则桥头可能铺成却无法走过。 */
    public static boolean clearTemplateBridgeHeadroom(WorldGenLevel world, List<BlockPos> surfaceColumns,
                                                       RoadData road, ModConfig cfg) {
        return clearBridgeHeadroom(world, surfaceColumns, road, cfg);
    }

    /**
     * 必需净空有一列不能施工时，整站先不挖。模板和程序桥都能据此拒建，避免写完甲板才发现路面被堵住。
     */
    public static boolean clearBridgeHeadroom(WorldGenLevel world, List<BlockPos> surfaceColumns,
                                              RoadData road, int height, boolean flattenBumps) {
        return clearBridgeHeadroom(world, surfaceColumns, road, height, flattenBumps ? MAX_BUMP_CUT : 0);
    }

    /** 桥身与桥口共用本片段快照，关闭可选削坡仍保留必要净空。 */
    public static boolean clearBridgeHeadroom(WorldGenLevel world, List<BlockPos> surfaceColumns,
                                              RoadData road, ModConfig config) {
        return clearBridgeHeadroom(world, surfaceColumns, road, bridgeHeadroom(config),
                bumpCutEnabled(config) ? bumpCutMaxBlocks(config) : 0);
    }

    /** 桥外侧的可选清障使用同一份净空和削坡预算。 */
    public static int clearForcedHeadroom(WorldGenLevel world, BlockPos surface, RoadData road, ModConfig config) {
        List<BlockPos> removals = planBridgeColumn(world, surface, road, bridgeHeadroom(config),
                bumpCutEnabled(config) ? bumpCutMaxBlocks(config) : 0);
        return removals == null ? 0 : removeTopDown(world, removals);
    }

    private static boolean clearBridgeHeadroom(WorldGenLevel world, List<BlockPos> surfaceColumns,
                                               RoadData road, int height, int maxCut) {
        int headroom = Math.clamp(height, 1, 16);
        List<BlockPos> removals = new ArrayList<>();
        for (BlockPos surface : surfaceColumns) {
            List<BlockPos> column = planBridgeColumn(world, surface, road, headroom, maxCut);
            if (column == null) return false;
            removals.addAll(column);
        }
        removeTopDown(world, removals);
        return true;
    }

    private static List<BlockPos> planBridgeColumn(WorldGenLevel world, BlockPos surface, RoadData road,
                                                   int headroom, int maxCut) {
        int x = surface.getX(), z = surface.getZ();
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CLEAR, x, surface.getY(), z)) return null;
        int motionTop = world.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        int columnTop = Math.max(motionTop, world.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z));
        int bumpHeight = motionTop - surface.getY();
        if (bumpHeight > headroom && bumpHeight <= maxCut) {
            // 突起属于可选土方。上方的保护块或落块有冲突时，保留凸起，仍可施工必需净空。
            List<BlockPos> extended = planBridgeBand(world, surface, road, bumpHeight, columnTop);
            if (extended != null) return extended;
        }
        return planBridgeBand(world, surface, road, headroom, columnTop);
    }

    /** 从脚底向上记录会写入的位置，避免凭一个预估的地形高度判定结构是否能安全清除。 */
    private static List<BlockPos> planBridgeBand(WorldGenLevel world, BlockPos surface, RoadData road,
                                                 int clearHeight, int columnTop) {
        List<BlockPos> removals = null;
        int top = Math.min(world.getMaxBuildHeight(), surface.getY() + clearHeight);
        for (int y = surface.getY(); y < top; y++) {
            BlockPos pos = surface.atY(y);
            if (world.getBlockState(pos).isAir()) continue;
            if (isProtected(world, pos, road)) return null;
            if (removals == null) removals = new ArrayList<>();
            removals.add(pos);
        }
        // 落块扫描从实际要挖的最高一格之上开始，检查结束前不能先拔掉下方支撑。
        FallingCapPlan falling = planFallingCap(world, surface, road, clearHeight, columnTop, ALLOW_NONE);
        if (!falling.safe()) return null;
        if (removals == null) return falling.removable();
        if (!falling.removable().isEmpty()) removals.addAll(falling.removable());
        return removals;
    }

    public static ClearanceCheck checkAboveColumn(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int requestedHeight, boolean stabilizeFallingCap) {
        int clearHeight = Math.max(1, Math.min(16, requestedHeight));
        return planClearance(world, surfacePos, road, clearHeight, stabilizeFallingCap, ALLOW_NONE).check();
    }

    public static ClearanceCheck checkAboveColumnExact(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int clearHeight, boolean stabilizeFallingCap) {
        return checkAboveColumnExact(world, surfacePos, road, clearHeight, stabilizeFallingCap, ALLOW_NONE);
    }

    public static ClearanceCheck checkAboveColumnExact(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int clearHeight, boolean stabilizeFallingCap,
            Predicate<BlockPos> allowedExistingBlock) {
        return planClearance(world, surfacePos, road, Math.max(1, clearHeight), stabilizeFallingCap,
                allowedExistingBlock == null ? ALLOW_NONE : allowedExistingBlock).check();
    }

    /** 在净空清理前也可检查落块风险，避免写入顺序影响安全判定。 */
    public static boolean stabilizeFallingCap(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int clearedHeight) {
        FallingCapPlan plan = planFallingCap(world, surfacePos, road, Math.max(1, clearedHeight), ALLOW_NONE);
        if (!plan.safe()) return false;
        removeTopDown(world, plan.removable());
        return true;
    }

    private static ClearancePlan planClearance(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int clearHeight, boolean stabilizeFallingCap,
            Predicate<BlockPos> allowedExistingBlock) {
        if (world == null || surfacePos == null) {
            return new ClearancePlan(ClearanceCheck.failure("invalid-clearance-column", surfacePos), List.of());
        }
        for (int i = 0; i < clearHeight; i++) {
            BlockPos position = surfacePos.above(i);
            if (!world.getBlockState(position).isAir() && isProtected(world, position, road)
                    && !allowedExistingBlock.test(position)) {
                // 把「挡住净空的那个方块」带进 reason。
                // 起因是 N-10：整局只有 2 站报 protected-headroom，但日志只给坐标不给方块 id，
                // 于是「这洞是石头堵的还是别的 mod 的结构挡的」只能靠猜。
                // 这里用 `protected-headroom:<blockId>`，让隧道的 PROTECTED_GAP 行直接多出一段可 grep 的方块名。
                return new ClearancePlan(ClearanceCheck.failure(
                        "protected-headroom:" + blockId(world, position), position), List.of());
            }
        }
        if (!stabilizeFallingCap) {
            return new ClearancePlan(ClearanceCheck.success(), List.of());
        }
        FallingCapPlan falling = planFallingCap(world, surfacePos, road, clearHeight, allowedExistingBlock);
        if (!falling.safe()) {
            return new ClearancePlan(ClearanceCheck.failure(falling.reason(), falling.position()), List.of());
        }
        return new ClearancePlan(ClearanceCheck.success(), falling.removable());
    }

    /** 方块注册名（{@code minecraft:stone} / {@code bettershafts:...}），用于把净空否决点写进日志。 */
    private static String blockId(WorldGenLevel world, BlockPos position) {
        try {
            return net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(world.getBlockState(position).getBlock()).toString();
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static FallingCapPlan planFallingCap(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int clearedHeight, Predicate<BlockPos> allowedExistingBlock) {
        int capY = fallingCapStartY(surfacePos.getY(), clearedHeight);
        if (capY >= world.getMaxBuildHeight()) return FallingCapPlan.safe(List.of());
        int columnTop = Math.max(
                world.getHeight(Heightmap.Types.WORLD_SURFACE_WG, surfacePos.getX(), surfacePos.getZ()),
                world.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                        surfacePos.getX(), surfacePos.getZ()));
        return planFallingCap(world, surfacePos, road, clearedHeight, columnTop, allowedExistingBlock);
    }

    private static FallingCapPlan planFallingCap(WorldGenLevel world, BlockPos surfacePos,
            RoadData road, int clearedHeight, int columnTop, Predicate<BlockPos> allowedExistingBlock) {
        FallingCapGeometry geometry = inspectFallingCap(
                surfacePos, clearedHeight, world.getMaxBuildHeight(), columnTop,
                y -> world.getBlockState(new BlockPos(surfacePos.getX(), y, surfacePos.getZ())));
        if (!geometry.complete()) {
            return FallingCapPlan.failure(geometry.reason(), geometry.position());
        }
        for (BlockPos position : geometry.removals()) {
            if (isProtected(world, position, road) && !allowedExistingBlock.test(position)) {
                String reason = isFallingBlock(world.getBlockState(position))
                        ? "protected-falling-block" : "protected-falling-cap";
                return FallingCapPlan.failure(reason, position);
            }
        }
        return FallingCapPlan.safe(geometry.removals());
    }

    public static FallingCapGeometry inspectFallingCap(BlockPos surfacePos,
                                                int clearedHeight,
                                                int maxBuildHeight,
                                                int columnTop,
                                                IntFunction<BlockState> stateAtY) {
        if (surfacePos == null || stateAtY == null) {
            return FallingCapGeometry.incomplete("invalid-falling-cap-column", surfacePos, List.of());
        }
        int capY = fallingCapStartY(surfacePos.getY(), clearedHeight);
        if (capY >= maxBuildHeight || columnTop <= capY) return FallingCapGeometry.complete(List.of());

        int limitY = Math.min(maxBuildHeight - 1, fallingCapEndY(surfacePos.getY(), clearedHeight));
        List<BlockPos> removable = new ArrayList<>();
        boolean fallingChain = false;
        for (int y = capY; y <= limitY; y++) {
            BlockState state = stateAtY.apply(y);
            if (fallingChain) {
                if (isFallingBlock(state)) {
                    removable.add(new BlockPos(surfacePos.getX(), y, surfacePos.getZ()));
                    continue;
                }
                return FallingCapGeometry.complete(removable);
            }
            if (state == null || state.isAir()) continue;
            if (isCapClutter(state)) {
                removable.add(new BlockPos(surfacePos.getX(), y, surfacePos.getZ()));
                continue;
            }
            if (isFallingBlock(state)) {
                removable.add(new BlockPos(surfacePos.getX(), y, surfacePos.getZ()));
                fallingChain = true;
                continue;
            }
            return FallingCapGeometry.complete(removable);
        }
        if (columnTop > limitY + 1) {
            BlockPos limit = new BlockPos(surfacePos.getX(), limitY + 1, surfacePos.getZ());
            return FallingCapGeometry.incomplete(
                    fallingChain ? "falling-column-scan-limit" : "falling-cap-scan-limit",
                    limit, removable);
        }
        return FallingCapGeometry.complete(removable);
    }

    public static int fallingCapStartY(int surfaceY, int clearedHeight) {
        long start = (long) surfaceY + Math.max(1, clearedHeight);
        return start > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) start;
    }

    public static int fallingCapEndY(int surfaceY, int clearedHeight) {
        long end = (long) fallingCapStartY(surfaceY, clearedHeight) + MAX_FALLING_SCAN;
        return end > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) end;
    }

    private static boolean isProtected(WorldGenLevel world, BlockPos position, RoadData road) {
        return wallBlocks(position) || RoadConstructionSafety.isProtectedPreparedBlock(world, position, road);
    }

    private static boolean wallBlocks(BlockPos position) {
        return net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CUT,
                position.getX(), position.getY(), position.getZ());
    }

    private static int removeTopDown(WorldGenLevel world, List<BlockPos> positions) {
        int removed = 0;
        for (int i = positions.size() - 1; i >= 0; i--) {
            BlockPos position = positions.get(i);
            // 保护可以在净空计划生成后发布，实际写入仍需查询长城。
            if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                    net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CUT,
                    position.getX(), position.getY(), position.getZ())) continue;
            if (world.setBlock(position, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_NEIGHBORS | Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS)) removed++;
        }
        return removed;
    }

    private static void removeLegacyCapClutter(WorldGenLevel world, BlockPos cap, RoadData road) {
        BlockState state = world.getBlockState(cap);
        if ((state.getBlock() instanceof BushBlock || state.getBlock() instanceof SnowLayerBlock)
                && !isProtected(world, cap, road)
                && !net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                        net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CUT,
                        cap.getX(), cap.getY(), cap.getZ())) {
            world.removeBlock(cap, false);
        }
    }

    /** 挖方后移除失去支撑的植物/雪链，避免悬挂装饰残留。 */
    public static int clearUnsupportedSurfaceClutter(WorldGenLevel world, BlockPos originalSurface,
                                                     RoadData road) {
        if (world == null || originalSurface == null) return 0;
        List<BlockPos> removals = inspectUnsupportedSurfaceClutter(
                originalSurface,
                world.getMaxBuildHeight(),
                y -> world.getBlockState(new BlockPos(originalSurface.getX(), y, originalSurface.getZ())));
        for (BlockPos removal : removals) {
            if (isProtected(world, removal, road)) return 0;
        }
        removeTopDown(world, removals);
        return removals.size();
    }

    static List<BlockPos> inspectUnsupportedSurfaceClutter(BlockPos originalSurface,
                                                            int maxBuildHeight,
                                                            IntFunction<BlockState> stateAtY) {
        if (originalSurface == null || stateAtY == null || originalSurface.getY() >= maxBuildHeight) {
            return List.of();
        }
        int limitY = Math.min(maxBuildHeight - 1,
                originalSurface.getY() + MAX_SURFACE_CLUTTER_SCAN - 1);
        ArrayList<BlockPos> removals = new ArrayList<>();
        boolean foundClutter = false;
        for (int y = originalSurface.getY(); y <= limitY; y++) {
            BlockState state = stateAtY.apply(y);
            if (state == null || state.isAir()) {
                if (foundClutter) break;
                continue;
            }
            if (!isCapClutter(state)) break;
            foundClutter = true;
            removals.add(new BlockPos(originalSurface.getX(), y, originalSurface.getZ()));
        }
        return List.copyOf(removals);
    }

    public static boolean isCapClutter(BlockState state) {
        return state != null
                && !state.hasBlockEntity()
                && (state.getBlock() instanceof BushBlock || state.getBlock() instanceof SnowLayerBlock
                || state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH)
                || state.is(Blocks.SOUL_TORCH) || state.is(Blocks.SOUL_WALL_TORCH));
    }

    public static boolean isFallingBlock(BlockState state) {
        return state != null && state.getBlock() instanceof FallingBlock;
    }

    private record ClearancePlan(ClearanceCheck check, List<BlockPos> capRemovals) {
        private ClearancePlan {
            capRemovals = List.copyOf(capRemovals);
        }
    }

    private record FallingCapPlan(boolean safe, String reason, BlockPos position, List<BlockPos> removable) {
        private FallingCapPlan {
            removable = List.copyOf(removable);
        }

        private static FallingCapPlan safe(List<BlockPos> removable) {
            return new FallingCapPlan(true, "ready", null, removable);
        }

        private static FallingCapPlan failure(String reason, BlockPos position) {
            return new FallingCapPlan(false, reason, position, List.of());
        }
    }
}
