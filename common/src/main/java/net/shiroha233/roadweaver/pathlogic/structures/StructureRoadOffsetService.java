/* 文件职责：结构道路偏移服务。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.search.StructurePredictor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 结构道路偏移服务
 */
public final class StructureRoadOffsetService {
    private StructureRoadOffsetService() {}

    private enum StructureCategory {
        VILLAGE,
        OTHER,
        UNKNOWN
    }

    private static final int MATCH_TOLERANCE_BLOCKS = 16;

    @Deprecated
    public static BlockPos adjustEndpoint(ServerLevel level, BlockPos endpoint, BlockPos otherEnd) {
        return endpoint;
    }

    public static List<RoadSegmentPlacement> trimPathNearStructure(
            ServerLevel level,
            List<RoadSegmentPlacement> segments,
            BlockPos rawStart,
            BlockPos rawEnd) {
        return trimPathNearStructure(level, segments, rawStart, rawEnd, false);
    }

    public static List<RoadSegmentPlacement> trimPathNearStructure(
            ServerLevel level, List<RoadSegmentPlacement> segments,
            BlockPos rawStart, BlockPos rawEnd, boolean fixedEnd) {
        return trimPathNearStructure(level, segments, rawStart, rawEnd, fixedEnd, null);
    }

    public static List<RoadSegmentPlacement> trimPathNearStructure(
            ServerLevel level, List<RoadSegmentPlacement> segments,
            BlockPos rawStart, BlockPos rawEnd, boolean fixedEnd, PlanningSnapshot snapshot) {
        if (segments == null || segments.size() < 3) return segments;
        if (!Level.OVERWORLD.equals(level.dimension())) return segments;
        // 结构预热已解析冷区块的村庄盒，裁线必须复用它，避免再退回固定退距。
        var connection = new StructureConnection(rawStart, rawEnd);
        boolean knownStartVillage = snapshot != null && snapshot.villageBoundaryAt(rawStart) != null;
        boolean knownEndVillage = snapshot != null && snapshot.villageBoundaryAt(rawEnd) != null;
        BoundingBox startVillageBox = snapshot == null ? null : snapshot.villageApproachBox(
                connection, segments.getFirst().middlePos(), true);
        BoundingBox endVillageBox = fixedEnd || snapshot == null ? null
                : snapshot.villageApproachBox(connection, segments.getLast().middlePos(), false);
        if (!knownStartVillage && startVillageBox == null && detectCategory(level, rawStart) == StructureCategory.VILLAGE) {
            startVillageBox = villageBounds(level, rawStart);
        }
        if (!fixedEnd && !knownEndVillage && endVillageBox == null
                && detectCategory(level, rawEnd) == StructureCategory.VILLAGE) {
            endVillageBox = villageBounds(level, rawEnd);
        }
        int startOffset = !knownStartVillage && startVillageBox == null ? getOffsetBlocksForEndpoint(level, rawStart) : 0;
        // 接点已经按主路的施工站定稿，通用的结构退距会把支路与主路剪断。
        int endOffset = !fixedEnd && !knownEndVillage && endVillageBox == null ? getOffsetBlocksForEndpoint(level, rawEnd) : 0;

        var trimmed = trimToBoundaries(segments, rawStart, rawEnd, startVillageBox, endVillageBox,
                startOffset, endOffset);
        if (!trimmed.isEmpty() && trimmed.size() != segments.size()) {
            org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                    "【村界交点裁线】 [ROAD-VILLAGE-TRIM] connection={}->{} stations={}->{} startBox={} endBox={} first={} last={}",
                    rawStart, rawEnd, segments.size(), trimmed.size(), startVillageBox, endVillageBox,
                    trimmed.getFirst().middlePos(), trimmed.getLast().middlePos());
        }
        return trimmed;
    }

    static List<RoadSegmentPlacement> trimToBoundaries(List<RoadSegmentPlacement> segments,
            BlockPos rawStart, BlockPos rawEnd, BoundingBox startVillageBox, BoundingBox endVillageBox,
            int startOffset, int endOffset) {
        if (startOffset <= 0 && endOffset <= 0 && startVillageBox == null && endVillageBox == null) {
            return segments;
        }

        int n = segments.size();
        int trimStart = 0;
        int trimEnd = n;

        if (startVillageBox != null) {
            // 裁去村庄整体包围盒内的首尾站点，在首个外侧站点接入村界。

            for (int i = 0; i < n; i++) {
                BlockPos pos = segments.get(i).middlePos();
                if (pos != null && !PlanningSnapshot.insideXZ(startVillageBox, pos.getX(), pos.getZ())) {
                    trimStart = i;
                    break;
                }
            }
        } else if (startOffset > 0) {
            long offsetSq = (long) startOffset * startOffset;
            for (int i = 0; i < n; i++) {
                BlockPos pos = segments.get(i).middlePos();
                long dx = (long) pos.getX() - rawStart.getX();
                long dz = (long) pos.getZ() - rawStart.getZ();
                long distSq = dx * dx + dz * dz;
                if (distSq >= offsetSq) {
                    trimStart = i;
                    break;
                }
            }
        }

        if (endVillageBox != null) {
            for (int i = n - 1; i >= 0; i--) {
                BlockPos pos = segments.get(i).middlePos();
                if (pos != null && !PlanningSnapshot.insideXZ(endVillageBox, pos.getX(), pos.getZ())) {
                    trimEnd = i + 1;
                    break;
                }
            }
        } else if (endOffset > 0) {
            long offsetSq = (long) endOffset * endOffset;
            for (int i = n - 1; i >= 0; i--) {
                BlockPos pos = segments.get(i).middlePos();
                long dx = (long) pos.getX() - rawEnd.getX();
                long dz = (long) pos.getZ() - rawEnd.getZ();
                long distSq = dx * dx + dz * dz;
                if (distSq >= offsetSq) {
                    trimEnd = i + 1;
                    break;
                }
            }
        }

        if (trimEnd - trimStart < RoadConstants.MIN_ROAD_STATIONS) {
            // 仅缩减普通退距。村界由实际包围盒决定，短接驳不能靠侵入村庄凑站数。
            int budget = Math.max(0, n - RoadConstants.MIN_ROAD_STATIONS);
            if (startVillageBox == null) {
                int reserveEnd = endVillageBox == null ? Math.min(n - trimEnd, budget / 2) : n - trimEnd;
                trimStart = Math.min(trimStart, Math.max(0, budget - reserveEnd));
            }
            if (endVillageBox == null) trimEnd = Math.max(trimEnd, Math.min(n, trimStart + RoadConstants.MIN_ROAD_STATIONS));
            if (trimStart >= trimEnd) return List.of();
        }

        return new ArrayList<>(segments.subList(trimStart, trimEnd));
    }

    /** 村庄端点返回实际结构包围盒；未加载时不阻塞取块，返回无盒而非主动生成。 */
    private static BoundingBox villageBounds(ServerLevel level, BlockPos endpoint) {
        if (level == null || endpoint == null || !Level.OVERWORLD.equals(level.dimension())) return null;
        ChunkAccess chunk = level.getChunkSource().getChunkNow(endpoint.getX() >> 4, endpoint.getZ() >> 4);
        if (chunk == null) return null;
        for (Map.Entry<Structure, StructureStart> entry : chunk.getAllStarts().entrySet()) {
            StructureStart start = entry.getValue();
            if (start == null || !start.isValid()) continue;
            BoundingBox box = start.getBoundingBox();
            if (box != null && PlanningSnapshot.insideXZ(box, endpoint.getX(), endpoint.getZ())) {
                return box;
            }
        }
        return null;
    }

    public static int getOffsetBlocksForEndpoint(ServerLevel level, BlockPos endpoint) {
        StructureCategory cat = detectCategory(level, endpoint);
        var cfg = ConfigService.routeSettings();
        return switch (cat) {
            // 道路在村界交点落地并锁定该处实测高度，之后仍按建筑栅格检查路幅。

            case VILLAGE -> cfg.villageRoadOffset();
            case OTHER -> cfg.otherStructureRoadOffset();
            default -> 0;
        };
    }

    private static StructureCategory detectCategory(ServerLevel level, BlockPos endpoint) {
        if (!Level.OVERWORLD.equals(level.dimension())) return StructureCategory.UNKNOWN;

        int cx = endpoint.getX() >> 4;
        int cz = endpoint.getZ() >> 4;
        int searchRadius = 1;
        int tolerance = Math.max(MATCH_TOLERANCE_BLOCKS, ConfigService.routeSettings().pathGridStep() + 8);
        long tol2 = (long) tolerance * (long) tolerance;

        List<StructureInfo> villageInfos = StructurePredictor.predictOverworldStructuresInRect(
                level,
                cx - searchRadius, cz - searchRadius,
                cx + searchRadius, cz + searchRadius,
                true,
                List.of("#minecraft:village"),
                List.of()
        );
        if (villageInfos != null && !villageInfos.isEmpty()) {
            for (StructureInfo info : villageInfos) {
                BlockPos p = info.pos();
                long dx = (long) p.getX() - endpoint.getX();
                long dz = (long) p.getZ() - endpoint.getZ();
                if (dx * dx + dz * dz <= tol2) {
                    return StructureCategory.VILLAGE;
                }
            }
        }

        var cfg = ConfigService.routeSettings();
        List<String> whitelist = cfg.structureWhitelist();
        if (whitelist != null && !whitelist.isEmpty()) {
            List<StructureInfo> otherInfos = StructurePredictor.predictOverworldStructuresInRect(
                    level,
                    cx - searchRadius, cz - searchRadius,
                    cx + searchRadius, cz + searchRadius,
                    true,
                    whitelist,
                    cfg.structureBlacklist()
            );
            if (otherInfos != null && !otherInfos.isEmpty()) {
                for (StructureInfo info : otherInfos) {
                    BlockPos p = info.pos();
                    long dx = (long) p.getX() - endpoint.getX();
                    long dz = (long) p.getZ() - endpoint.getZ();
                    if (dx * dx + dz * dz <= tol2) {
                        return StructureCategory.OTHER;
                    }
                }
            }
        }

        return StructureCategory.UNKNOWN;
    }
}
