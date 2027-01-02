/* 文件职责：按结构片落位解析碰撞形状、村道路面和可清理方块。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import com.google.common.collect.MapMaker;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.longs.Long2ByteArrayMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMaps;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DirtPathBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.JigsawReplacementProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.shiroha233.roadweaver.compat.SinglePoolElementTemplateAccess;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.util.TaskFailures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** 上方潜在掉落方块的占地判定，未知状态由调用方处理。 */
enum FallingCapOccupancy {
    AIR,
    SOLID,
    REMOVABLE,
    UNKNOWN
}

/** 惰性解析结构模板的实心、可清杂物与掉落方块占地，按方块数限制缓存。 */
final class PieceOccupancy {
    /** 结构占地诊断使用道路统一日志分类。 */
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("roadweaver");
    private static final int MAX_CACHED_BLOCKS = 200_000;
    private static final int MAX_LOGGED_UNSUPPORTED_CLASSES = 64;
    private static final byte OTHER_SOLID = 1;
    private static final byte CLUTTER = 1 << 1;
    private static final byte FALLING = 1 << 2;
    private static final byte VILLAGE_PATH = 1 << 3;
    private static final byte COARSE_DIRT = 1 << 4;
    private static final byte SOLID = OTHER_SOLID | VILLAGE_PATH | COARSE_DIRT;

    // 弱键仍按实例身份去重，值只有 Boolean。模板被回收后累计数保留，诊断不延长模板寿命。
    private static final Object RESOLVE_LOCK = new Object();
    private static final java.util.Set<StructureTemplate> RESOLVED_TEMPLATES =
            java.util.Collections.newSetFromMap(new MapMaker().weakKeys().makeMap());
    private static long resolvedTemplateCount;
    private static long resolveCount;
    private static long resolveNanos;
    private static long resolveBlocks;
    private static long resolveOverflow;
    private static long resolveNotPalette;
    private static long resolveNullTemplate;
    private static long resolveFailed;

    static void clearResolveDiagnostics() {
        synchronized (RESOLVE_LOCK) {
            RESOLVED_TEMPLATES.clear();
            resolvedTemplateCount = 0L;
            resolveCount = 0L;
            resolveNanos = 0L;
            resolveBlocks = 0L;
            resolveOverflow = 0L;
            resolveNotPalette = 0L;
            resolveNullTemplate = 0L;
            resolveFailed = 0L;
        }
    }

    private final Supplier<StructureTemplate> templateResolver;
    private final BlockPos origin;
    private final Mirror mirror;
    private final Rotation rotation;
    private final BlockPos rotationPivot;
    private final boolean replaceJigsaws;
    private final List<StructureProcessor> processors;
    private final Function<List<BlockPos>, Map<Long, AccurateHeightSample>> terrainProjection;
    private volatile Long2ByteMap occupied;
    private volatile List<AABB> collisionBoxes;
    /** 所有碰撞形状的并集包围盒，用于在逐形状扫描前快速排除远离道路的查询。 */
    private volatile AABB collisionAabbBounds;
    private PieceShapeIndex shapeIndex;
    private volatile boolean resolved;
    private volatile boolean available;

    PieceOccupancy(Supplier<StructureTemplate> templateResolver, BlockPos origin, Mirror mirror,
                   Rotation rotation, BlockPos rotationPivot, boolean replaceJigsaws) {
        this(templateResolver, origin, mirror, rotation, rotationPivot, replaceJigsaws, List.of(), null);
    }

    PieceOccupancy(Supplier<StructureTemplate> templateResolver, BlockPos origin, Mirror mirror,
                   Rotation rotation, BlockPos rotationPivot, boolean replaceJigsaws,
                   List<StructureProcessor> processors) {
        this(templateResolver, origin, mirror, rotation, rotationPivot, replaceJigsaws, processors, null);
    }

    PieceOccupancy(Supplier<StructureTemplate> templateResolver, BlockPos origin, Mirror mirror,
                   Rotation rotation, BlockPos rotationPivot, boolean replaceJigsaws,
                   List<StructureProcessor> processors,
                   Function<List<BlockPos>, Map<Long, AccurateHeightSample>> terrainProjection) {
        this.templateResolver = templateResolver;
        this.origin = origin;
        this.mirror = mirror;
        this.rotation = rotation;
        this.rotationPivot = rotationPivot;
        this.replaceJigsaws = replaceJigsaws;
        this.processors = processors == null ? List.of() : List.copyOf(processors);
        this.terrainProjection = terrainProjection;
    }

    private PieceOccupancy(Long2ByteMap occupied) {
        this(occupied, null);
    }

    private PieceOccupancy(Long2ByteMap occupied, List<AABB> suppliedCollisionBoxes) {
        this.templateResolver = null;
        this.origin = BlockPos.ZERO;
        this.mirror = Mirror.NONE;
        this.rotation = Rotation.NONE;
        this.rotationPivot = BlockPos.ZERO;
        this.replaceJigsaws = false;
        this.processors = List.of();
        this.terrainProjection = null;
        this.occupied = freezeOccupied(occupied);
        if (suppliedCollisionBoxes == null) {
            List<AABB> boxes = new ArrayList<>(occupied.size());
            for (long key : occupied.keySet()) {
                BlockPos pos = BlockPos.of(key);
                boxes.add(new AABB(pos));
            }
            this.collisionBoxes = List.copyOf(boxes);
        } else {
            this.collisionBoxes = List.copyOf(suppliedCollisionBoxes);
        }
        this.collisionAabbBounds = unionBounds(this.collisionBoxes);
        this.shapeIndex = PieceShapeIndex.build(this.collisionBoxes, this.collisionAabbBounds);
        this.resolved = true;
        this.available = true;
    }

    static PieceOccupancy forTest(Map<BlockPos, BlockState> blocks) {
        return fromBlocks(blocks);
    }

    /** 将已确认的实际方块固化成不可变占地，供现存功能建筑与测试夹具共用。 */
    static PieceOccupancy fromBlocks(Map<BlockPos, BlockState> blocks) {
        // 实时传送石只有一两块，避免为它们保留整张哈希表。
        Long2ByteMap classified = blocks == null || blocks.size() <= 2
                ? new Long2ByteArrayMap() : new Long2ByteOpenHashMap();
        List<AABB> shapes = new ArrayList<>();
        if (blocks != null) {
            for (Map.Entry<BlockPos, BlockState> entry : blocks.entrySet()) {
                BlockPos position = entry.getKey();
                BlockState state = entry.getValue();
                if (position == null || ignoredState(state)) continue;
                classified.mergeByte(position.asLong(), classify(state),
                        (byte left, byte right) -> (byte) (left | right));
                if (!AboveColumnClearer.isCapClutter(state)) {
                    var collision = state.getCollisionShape(
                            EmptyBlockGetter.INSTANCE, position, CollisionContext.empty());
                    // 直接收集世界坐标形状，省去每个方块的临时列表和局部包围盒。
                    collision.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) -> shapes.add(new AABB(
                            minX + position.getX(), minY + position.getY(), minZ + position.getZ(),
                            maxX + position.getX(), maxY + position.getY(), maxZ + position.getZ())));
                }
            }
        }
        return new PieceOccupancy(classified, shapes);
    }

    static PieceOccupancy forPiece(ServerLevel level, StructurePiece piece) {
        if (level == null || piece == null) return null;
        if (piece instanceof PoolElementStructurePiece pool
                && pool.getElement() instanceof SinglePoolElement single) {
            // 单模板池在常规世界生成中会替换拼图。其它模板仅按显式配置启用。
            return new PieceOccupancy(
                    () -> single instanceof SinglePoolElementTemplateAccess templateAccess
                            ? templateAccess.roadweaver$getTemplate(level.getStructureManager())
                            : null,
                    pool.getPosition(), Mirror.NONE, pool.getRotation(), BlockPos.ZERO, true,
                    List.of(), single.getProjection() == net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool.Projection.TERRAIN_MATCHING
                            ? positions -> AccurateHeightSampler.create(level)
                                    .sampleValidationColumns(positions, ignored -> {}).samples()
                            : null);
        }
        if (piece instanceof TemplateStructurePiece templatePiece) {
            StructurePlaceSettings settings = templatePiece.placeSettings();
            if (settings != null) {
                return new PieceOccupancy(
                        templatePiece::template,
                        templatePiece.templatePosition(),
                        settings.getMirror(),
                        settings.getRotation(),
                        settings.getRotationPivot(),
                        settings.getProcessors().contains(JigsawReplacementProcessor.INSTANCE),
                        settings.getProcessors());
            }
        }
        String className = piece.getClass().getName();
        // 同一种结构片只记录一次，避免同个世界中重复出现时刷屏。
        if (StructureAvoidanceCache.UNSUPPORTED_PIECE_CLASSES.size() < MAX_LOGGED_UNSUPPORTED_CLASSES
                && StructureAvoidanceCache.UNSUPPORTED_PIECE_CLASSES.add(className)) {
            LOGGER.info("【结构片段类型不支持，使用既有占地替代判据】 " + "RoadWeaver structure occupancy fallback for unsupported piece type: {} "
                    + "(logged once per piece type)", className);
        }
        return null;
    }

    Boolean intersects(int x, int z, int minY, int maxY, int horizontalRadius) {
        ensureResolved();
        Long2ByteMap blocks = occupied;
        if (!available || blocks == null) return null;
        List<AABB> shapes = collisionBoxes;
        // 已解析且碰撞盒为空的装饰模板有效，避免回退为整块占用。

        if (shapes != null) {
            AABB roadBox = new AABB(
                    x - horizontalRadius, minY, z - horizontalRadius,
                    x + horizontalRadius + 1.0D, maxY + 1.0D, z + horizontalRadius + 1.0D);
            AABB bounds = collisionAabbBounds;
            if (bounds != null && !bounds.intersects(roadBox)) return false;
            if (shapeIndex != null) return shapeIndex.intersects(roadBox);
            for (AABB shape : shapes) {
                if (shape != null && shape.intersects(roadBox)) return true;
            }
            return false;
        }
        for (int px = x - horizontalRadius; px <= x + horizontalRadius; px++) {
            for (int pz = z - horizontalRadius; pz <= z + horizontalRadius; pz++) {
                for (int py = minY; py <= maxY; py++) {
                    if (blocks.containsKey(BlockPos.asLong(px, py, pz))) return true;
                }
            }
        }
        return false;
    }

    /** 查询已经旋转到世界坐标的村道路面，空模板和普通泥土不能作为接驳目标。 */
    boolean isVillagePath(int x, int y, int z) {
        ensureResolved();
        if (!available || occupied == null) return false;
        byte kind = occupied.get(BlockPos.asLong(x, y, z));
        return (kind & VILLAGE_PATH) != 0;
    }

    /** 施工有实地路面可复核时也能沿用街道模板中的砂土。规划时仍只把土径作为接驳目标。 */
    boolean isVillagePaving(BlockPos floor) {
        ensureResolved();
        if (!available || occupied == null) return false;
        byte kind = occupied.get(floor.asLong());
        // 同一位置的候选调色板含有建筑实块时，不能单凭另一套调色板的土径放行。
        return (kind & OTHER_SOLID) == 0 && (kind & (VILLAGE_PATH | COARSE_DIRT)) != 0;
    }

    Boolean intersectsSolid(int x, int z, int minY, int maxY) {
        ensureResolved();
        Long2ByteMap blocks = occupied;
        if (!available || blocks == null) return null;
        for (int py = minY; py <= maxY; py++) {
            byte kind = blocks.get(BlockPos.asLong(x, py, z));
            if ((kind & SOLID) != 0) return true;
        }
        return false;
    }

    FallingCapOccupancy fallingCapOccupancyAt(int x, int y, int z) {
        ensureResolved();
        Long2ByteMap blocks = occupied;
        if (!available || blocks == null) return FallingCapOccupancy.UNKNOWN;
        byte kind = blocks.get(BlockPos.asLong(x, y, z));
        if ((kind & FALLING) != 0) return FallingCapOccupancy.REMOVABLE;
        // 植物和薄雪由清障移除，不能单独把道路标成建筑保护缺口。
        return (kind & SOLID) != 0 ? FallingCapOccupancy.SOLID : FallingCapOccupancy.AIR;
    }

    String kind() {
        ensureResolved();
        return available && occupied != null ? "template-blocks" : "fallback-box";
    }

    BoundingBox collisionBounds() {
        ensureResolved();
        if (!available) return null;
        AABB bounds = collisionAabbBounds;
        if (bounds == null) return null;
        return new BoundingBox(
                (int) Math.floor(bounds.minX), (int) Math.floor(bounds.minY), (int) Math.floor(bounds.minZ),
                (int) Math.ceil(bounds.maxX) - 1, (int) Math.ceil(bounds.maxY) - 1, (int) Math.ceil(bounds.maxZ) - 1);
    }

    /** 随坡落位只改变高度，原始片盒仍可用于水平快筛与村庄归属。 */
    boolean hasTerrainProjection() {
        return terrainProjection != null;
    }

    private void ensureResolved() {
        if (resolved) return;
        synchronized (this) {
            if (resolved) return;
            long startedNanos = System.nanoTime();   // 取证用，不参与判定
            StructureTemplate source = null;
            boolean nullTemplate = false;
            boolean notPalette = false;
            boolean overflow = false;
            boolean failed = false;
            boolean incomplete = false;
            int blocksRead = 0;
            try {
                StructureTemplate template = templateResolver.get();
                if (template == null) { nullTemplate = true; return; }
                source = template;
                if (!(template instanceof StructureTemplatePaletteAccess paletteAccess)) { notPalette = true; return; }
                List<StructureTemplate.Palette> palettes = paletteAccess.roadweaver$getPalettes();
                // 投影预扫与正式落位共用本次解码结果，失败重试及其他模板仍读取当前标记。
                Map<String, BlockState> replacements = new HashMap<>();
                var projected = projectedHeights(palettes, replacements);
                var blocks = new Long2ByteOpenHashMap();
                List<AABB> shapes = new ArrayList<>();
                for (StructureTemplate.Palette palette : palettes) {
                    // 同一调色板只保留每个位置最后的有效落块。备选调色板独立落位，再合并保护范围。
                    var placed = new LongOpenHashSet();
                    for (var info : palette.blocks().reversed()) {
                        BlockState state = placementState(info, replacements);
                        if (ignoredState(state) || !placed.add(info.pos().asLong())) continue;
                        BlockPos transformed = StructureTemplate.transform(
                                info.pos(), mirror, rotation, rotationPivot).offset(origin);
                        if (terrainProjection != null) {
                            var height = projected.get(AccurateHeightSample.key(transformed.getX(), transformed.getZ()));
                            if (height == null) throw new PlanningSnapshotUnavailableException(
                                    "地形匹配结构缺少天然投影列 position=" + transformed);
                            // 与原版 TERRAIN_MATCHING 的 WORLD_SURFACE_WG、offset=-1 一致，保留模板局部高差。
                            transformed = transformed.atY(height.worldSurfaceWg() - 1 + info.pos().getY());
                        }
                        blocks.mergeByte(transformed.asLong(), classify(state),
                                (byte left, byte right) -> (byte) (left | right));
                        if (!AboveColumnClearer.isCapClutter(state)) {
                            BlockState transformedState = state.mirror(mirror).rotate(rotation);
                            var collision = transformedState.getCollisionShape(
                                    EmptyBlockGetter.INSTANCE, transformed, CollisionContext.empty());
                            // 投影后的位置在本次同步遍历中固定，沿用原形状枚举顺序。
                            BlockPos placedPosition = transformed;
                            collision.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) -> shapes.add(new AABB(
                                    minX + placedPosition.getX(), minY + placedPosition.getY(), minZ + placedPosition.getZ(),
                                    maxX + placedPosition.getX(), maxY + placedPosition.getY(), maxZ + placedPosition.getZ())));
                        }
                        blocksRead++;
                        if (blocks.size() > MAX_CACHED_BLOCKS) { overflow = true; return; }
                    }
                }
                occupied = freezeOccupied(blocks);
                collisionBoxes = List.copyOf(shapes);
                collisionAabbBounds = unionBounds(collisionBoxes);
                shapeIndex = PieceShapeIndex.build(collisionBoxes, collisionAabbBounds);
                available = true;
            } catch (PlanningSnapshotUnavailableException unavailable) {
                incomplete = true;
                throw unavailable;
            } catch (RuntimeException failure) {
                incomplete = true;
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                incomplete = false;
                failed = true;
                available = false;
            } finally {
                resolved = !incomplete;
                recordResolution(startedNanos, blocksRead, source,
                        nullTemplate, notPalette, overflow, failed);
            }
        }
    }

    /** 构建表只归本次解析持有，发布后不再修改；空和单格占地无需保留构建表。 */
    private static Long2ByteMap freezeOccupied(Long2ByteMap blocks) {
        if (blocks.isEmpty()) return Long2ByteMaps.EMPTY_MAP;
        if (blocks.size() == 1) {
            var entry = Long2ByteMaps.fastIterator(blocks).next();
            return Long2ByteMaps.singleton(entry.getLongKey(), entry.getByteValue());
        }
        return Long2ByteMaps.unmodifiable(blocks);
    }

    /** 模板首次解码时批量补齐实际落块列，后续碰撞和村道查询共用同一份冻结投影。 */
    private Map<Long, AccurateHeightSample> projectedHeights(List<StructureTemplate.Palette> palettes,
                                                            Map<String, BlockState> replacements) {
        if (terrainProjection == null) return Map.of();
        var columns = new java.util.LinkedHashMap<Long, BlockPos>();
        for (var palette : palettes) {
            for (var info : palette.blocks()) {
                if (ignoredState(placementState(info, replacements))) continue;
                var transformed = StructureTemplate.transform(info.pos(), mirror, rotation, rotationPivot).offset(origin);
                columns.putIfAbsent(AccurateHeightSample.key(transformed.getX(), transformed.getZ()), transformed);
            }
        }
        if (columns.isEmpty()) return Map.of();
        try {
            return terrainProjection.apply(List.copyOf(columns.values()));
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            throw new PlanningSnapshotUnavailableException("地形匹配结构投影未完成 reason=" + failure);
        }
    }

    /** 原版先用拼图的最终状态替换连接标记，落位时再镜像和旋转。解析无需读取世界区块。 */
    private BlockState placementState(StructureTemplate.StructureBlockInfo info, Map<String, BlockState> replacements) {
        if (!replaceJigsaws || !info.state().is(Blocks.JIGSAW) || info.nbt() == null) return info.state();
        String finalState = info.nbt().getString("final_state");
        if (finalState.isEmpty()) return null;
        return replacements.computeIfAbsent(finalState, PieceOccupancy::parseReplacement);
    }

    private static BlockState parseReplacement(String finalState) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), finalState, true).blockState();
        } catch (CommandSyntaxException invalid) {
            // 原版处理器舍弃无法解析的连接点，模板中其他方块仍然有效。
            return Blocks.AIR.defaultBlockState();
        }
    }

    /** 每 256 次解析记录一组累计统计，包含取不到模板和占地超限的次数。 */
    private static void recordResolution(long startedNanos, int blocksRead, StructureTemplate source,
                                         boolean nullTemplate, boolean notPalette,
                                         boolean overflow, boolean failed) {
        long elapsed = System.nanoTime() - startedNanos;
        long count;
        long templates;
        long totalNanos;
        long totalBlocks;
        synchronized (RESOLVE_LOCK) {
            resolveNanos += elapsed;
            resolveBlocks += blocksRead;
            if (nullTemplate) resolveNullTemplate++;
            if (notPalette) resolveNotPalette++;
            if (overflow) resolveOverflow++;
            if (failed) resolveFailed++;
            if (source != null && RESOLVED_TEMPLATES.add(source)) resolvedTemplateCount++;
            count = ++resolveCount;
            templates = resolvedTemplateCount;
            totalNanos = resolveNanos;
            totalBlocks = resolveBlocks;
        }
        if ((count & 255L) == 0L) {
            LOGGER.info("【结构占地解析及模板复用统计】 " + "STRUCTURE_RESOLVE count={} templates={} reuse={} avgMs={} totalMs={} blocks={} "
                            + "overflow={} notPalette={} nullTemplate={} failed={}",
                    count, templates,
                    String.format(java.util.Locale.ROOT, "%.2f", templates == 0 ? 0.0 : (double) count / templates),
                    String.format(java.util.Locale.ROOT, "%.3f", count == 0 ? 0.0 : totalNanos / 1.0e6 / count),
                    String.format(java.util.Locale.ROOT, "%.1f", totalNanos / 1.0e6),
                    totalBlocks, resolveOverflow, resolveNotPalette, resolveNullTemplate, resolveFailed);
        }
    }

    private static boolean ignoredState(BlockState state) {
        return state == null || state.isAir() || state.is(Blocks.STRUCTURE_VOID)
                || state.is(Blocks.JIGSAW);
    }

    private static byte classify(BlockState state) {
        if (state.getBlock() instanceof DirtPathBlock) return VILLAGE_PATH;
        if (state.is(Blocks.COARSE_DIRT)) return COARSE_DIRT;
        if (AboveColumnClearer.isFallingBlock(state)) return FALLING;
        if (AboveColumnClearer.isCapClutter(state)) return CLUTTER;
        return OTHER_SOLID;
    }

    /** 计算碰撞形状的整体包围盒。空形状返回 null，保留原有空模板语义。 */
    private static AABB unionBounds(List<AABB> shapes) {
        if (shapes == null || shapes.isEmpty()) return null;
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        for (AABB shape : shapes) {
            if (shape == null) continue;
            minX = Math.min(minX, shape.minX);
            minY = Math.min(minY, shape.minY);
            minZ = Math.min(minZ, shape.minZ);
            maxX = Math.max(maxX, shape.maxX);
            maxY = Math.max(maxY, shape.maxY);
            maxZ = Math.max(maxZ, shape.maxZ);
        }
        if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
                || !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)) {
            return null;
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }
}
