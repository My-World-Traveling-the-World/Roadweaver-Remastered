/* 文件职责：桥梁段规划器。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.util.Line;
import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;

import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;

/**
 * 桥梁段规划器
 */
public final class BridgeSegmentPlanner {
    private BridgeSegmentPlanner() {
    }

    /** 桥侧可清列归当前区块，且整个道路片段共享同一份施工占地。 */
    public static final class Context {
        private final ChunkPos chunk;
        private final List<RoadSegmentPlacement> stations;
        private final BridgeSegment geometry;
        private final int count;
        private final IntUnaryOperator stationAt;
        private final boolean sharedGeometry;
        private final long chunkKey;
        private final BridgeConstructionWater water;
        private final Int2BooleanOpenHashMap submerged = new Int2BooleanOpenHashMap();
        private BitSet occupied;

        private Context(ChunkPos chunk, List<RoadSegmentPlacement> stations, BridgeSegment geometry,
                        int count, IntUnaryOperator stationAt, boolean sharedGeometry, BridgeConstructionWater water) {
            this.chunk = chunk;
            this.chunkKey = chunk.toLong();
            this.stations = stations;
            this.geometry = geometry;
            this.count = count;
            this.stationAt = stationAt;
            this.sharedGeometry = sharedGeometry;
            this.water = water;
        }

        boolean writes(BlockPos position) {
            return !sharedGeometry || ChunkPos.asLong(position) == chunkKey;
        }

        public boolean hasLocalDeck(RoadSegmentPlacement station, Line line) {
            if (!sharedGeometry) return false;
            // 有实际甲板才补做桥。模板投影只擦到本块外侧时，不借机清理自然地形。
            for (BlockPos original : station.positions()) {
                BlockPos mapped = line == null || !line.isCurved() ? original : line.mapRoadPosition(original);
                if (writes(mapped)) return true;
            }
            return false;
        }

        public boolean hasLocalShell(RoadSegmentPlacement station, BlockPos prev, BlockPos next, Line line) {
            if (!sharedGeometry) return false;
            boolean curved = line != null && line.isCurved();
            var columns = curved ? line.mapRoadPositions(station.positions()) : station.positions();
            // 编译器的模板外扩会选中更远的区块，先按最大玻璃偏移排掉它们。
            int radius = ScenicBridgeShell.SIDE_REACH;
            boolean near = false;
            for (BlockPos column : columns) {
                if (column.getX() >= chunk.getMinBlockX() - radius && column.getX() <= chunk.getMaxBlockX() + radius
                        && column.getZ() >= chunk.getMinBlockZ() - radius && column.getZ() <= chunk.getMaxBlockZ() + radius) {
                    near = true;
                    break;
                }
            }
            if (!near) return false;
            return !ScenicBridgeShell.sideColumns(columns, curved ? line.mapRoadPosition(prev) : prev,
                    curved ? line.mapRoadPosition(next) : next, column -> !writes(column));
        }

        public boolean plannedSubmerged(int index, RoadSegmentPlacement station, Line line, int deckY) {
            if (!sharedGeometry || water == null) return false;
            // 一次施工切片中先选工法、后落块。复用站点判定，避免在两处重采噪声柱。
            return submerged.computeIfAbsent(index, ignored -> BridgeSegment.submerged(station, line, deckY, water));
        }

        void visitSideColumns(List<BlockPos> deck, int y, int radius, Consumer<BlockPos> visitor) {
            BitSet candidates = new BitSet(256);
            int baseX = chunk.getMinBlockX(), baseZ = chunk.getMinBlockZ();
            // 相邻甲板列的侧面常有重叠，按行合并后每列只检查一次。
            for (BlockPos column : deck) {
                int x = column.getX() - baseX, z = column.getZ() - baseZ;
                int left = Math.max(0, x - radius), right = Math.min(15, x + radius);
                if (left > right) continue;
                for (int row = Math.max(0, z - radius); row <= Math.min(15, z + radius); row++) {
                    candidates.set(row * 16 + left, row * 16 + right + 1);
                }
            }
            if (candidates.isEmpty()) return;
            candidates.andNot(occupied());
            for (int bit = candidates.nextSetBit(0); bit >= 0; bit = candidates.nextSetBit(bit + 1)) {
                visitor.accept(new BlockPos(baseX + (bit & 15), y, baseZ + (bit >>> 4)));
            }
        }

        private BitSet occupied() {
            if (occupied != null) return occupied;
            // 只有程序桥确实需要侧清才建立掩码，普通接岸列也要保护。
            BitSet columns = new BitSet(256);
            int baseX = chunk.getMinBlockX(), baseZ = chunk.getMinBlockZ();
            for (int local = 0; local < count; local++) {
                int index = stationAt.applyAsInt(local);
                var line = geometry.getLine(index);
                for (BlockPos original : stations.get(index).positions()) {
                    BlockPos column = line == null || !line.isCurved() ? original : line.mapRoadPosition(original);
                    int x = column.getX() - baseX, z = column.getZ() - baseZ;
                    if (x >= 0 && x < 16 && z >= 0 && z < 16) columns.set(z * 16 + x);
                }
            }
            occupied = columns;
            return columns;
        }
    }

    public static Context newContext(ChunkPos chunk, List<RoadSegmentPlacement> stations, BridgeSegment geometry,
                                     int localCount, IntUnaryOperator stationAt) {
        return newContext(chunk, stations, geometry, localCount, stationAt, true, null);
    }

    public static Context newContext(ChunkPos chunk, List<RoadSegmentPlacement> stations, BridgeSegment geometry,
                                     int localCount, IntUnaryOperator stationAt, boolean sharedGeometry) {
        return newContext(chunk, stations, geometry, localCount, stationAt, sharedGeometry, null);
    }

    public static Context newContext(ChunkPos chunk, List<RoadSegmentPlacement> stations, BridgeSegment geometry,
                                     int localCount, IntUnaryOperator stationAt, boolean sharedGeometry,
                                     BridgeConstructionWater water) {
        // 还在按现场水域扩张的跨度没有统一坐标，先保留中心块的作者身份。
        return new Context(chunk, stations, geometry, localCount, stationAt, sharedGeometry, water);
    }

    public static boolean processSegment(WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            BlockPos middle,
            BlockPos prev,
            BlockPos next,
            int roadWidth,
            int baseYForThis,
            int deckY,
            int segmentIndex,
            RandomSource random,
            ModConfig cfg,
            List<int[]> bridgeRanges,
            int[] baseYArr,
            int i,
            Context ctx) {
        return processSegment(world, road, seg, middle, prev, next, roadWidth, baseYForThis, deckY,
                segmentIndex, random, cfg, bridgeRanges, baseYArr, i, ctx, null);
    }

    public static boolean processSegment(WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            BlockPos middle,
            BlockPos prev,
            BlockPos next,
            int roadWidth,
            int baseYForThis,
            int deckY,
            int segmentIndex,
            RandomSource random,
            ModConfig cfg,
            List<int[]> bridgeRanges,
            int[] baseYArr,
            int i,
            Context ctx,
            Line geometryLine) {
        // Road.generateRoad has already encoded bridge deck and approach
        // elevations into RoadData.targetY.  Recomputing them per generated
        // chunk used to make decks, ramps, shoulders, and normal pavement
        // disagree at chunk borders.
        //
        // 纵断面是脚底高度；桥梁与普通整砖路都把实体块铺在它的下一层。
        int segDeckY = baseYForThis;
        boolean placePier = true;
        boolean placeRail = true;
        int rangeStart = i;
        int rangeEnd = i;
        if (!bridgeRanges.isEmpty()) {
            for (int[] r : bridgeRanges) {
                if (i >= r[0] && i <= r[1]) {
                    rangeStart = r[0];
                    rangeEnd = r[1];
                    if (i == r[0] || i == r[1]) {
                        placeRail = false;
                    }
                    break;
                }
            }
        }

        BridgeMaterialPalette palette = BridgeMaterialPalette.forRange(road, rangeStart, rangeEnd);
        // Runtime water detection may extend a bridge range as neighboring
        // chunks become available. Anchor the repeating body to the persisted
        // route index, never to that mutable range boundary.
        int bridgePhase = phaseForSegment(i);

        return BridgeBuilder.placeSegment(world, road, seg, middle, prev, next, roadWidth, segDeckY, bridgePhase,
                segmentIndex, random, cfg, placePier, placeRail, palette, geometryLine, ctx,
                ctx.plannedSubmerged(i, seg, geometryLine, segDeckY));
    }

    static int phaseForSegment(int segmentIndex) {
        return Math.floorMod(segmentIndex, 7);
    }
}
