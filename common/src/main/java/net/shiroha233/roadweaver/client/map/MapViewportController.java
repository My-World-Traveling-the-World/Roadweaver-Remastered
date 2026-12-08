/* 文件职责：地图视口请求协调。 */
package net.shiroha233.roadweaver.client.map;

import net.shiroha233.roadweaver.map.snapshot.MapRequestRect;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotCache;
import net.shiroha233.roadweaver.client.map.tile.SingleplayerTerrainTileManager;
import net.shiroha233.roadweaver.map.tile.core.MapTileAoi;
import net.shiroha233.roadweaver.map.tile.core.MapTileAoiLocator;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 地图视口请求协调。
 */
public final class MapViewportController {
    private static final int SNAPSHOT_PADDING_BLOCKS = 0;

    private MapViewportController() {}

    public static MapRequestRect currentRequestRect(MapView view) {
        return new MapRequestRect(
                (int) Math.floor(Math.min(view.getMinX(), view.getMaxX())) - SNAPSHOT_PADDING_BLOCKS,
                (int) Math.floor(Math.min(view.getMinZ(), view.getMaxZ())) - SNAPSHOT_PADDING_BLOCKS,
                (int) Math.ceil(Math.max(view.getMinX(), view.getMaxX())) + SNAPSHOT_PADDING_BLOCKS,
                (int) Math.ceil(Math.max(view.getMinZ(), view.getMaxZ())) + SNAPSHOT_PADDING_BLOCKS);
    }

    public static List<MapRequestRect> splitIncrementalRequests(MapRequestRect requestRect) {
        if (requestRect == null) return List.of();
        int minX = requestRect.minX();
        int minZ = requestRect.minZ();
        int maxX = requestRect.maxX();
        int maxZ = requestRect.maxZ();
        int width = Math.max(1, maxX - minX + 1);
        int height = Math.max(1, maxZ - minZ + 1);
        int innerMinX = minX + width / 4;
        int innerMaxX = maxX - width / 4;
        int innerMinZ = minZ + height / 4;
        int innerMaxZ = maxZ - height / 4;
        if (innerMinX >= innerMaxX || innerMinZ >= innerMaxZ) {
            return List.of(requestRect);
        }
        return List.of(
                new MapRequestRect(innerMinX, innerMinZ, innerMaxX, innerMaxZ),
                requestRect
        );
    }

    public static List<MapRequestRect> missingRects(MapRequestRect target, List<MapRequestRect> loadedRects) {
        if (target == null) return List.of();
        if (loadedRects == null || loadedRects.isEmpty()) return List.of(target);
        ArrayList<MapRequestRect> missing = new ArrayList<>();
        missing.add(target);
        for (MapRequestRect loaded : loadedRects) {
            if (loaded == null || missing.isEmpty()) continue;
            ArrayList<MapRequestRect> next = new ArrayList<>();
            for (MapRequestRect rect : missing) {
                next.addAll(subtract(rect, loaded));
            }
            missing = next;
        }
        return missing;
    }

    public static List<MapRequestRect> subtract(MapRequestRect source, MapRequestRect cut) {
        if (source == null) return List.of();
        if (cut == null || !source.intersects(cut)) return List.of(source);
        if (cut.contains(source)) return List.of();

        int ix0 = Math.max(source.minX(), cut.minX());
        int iz0 = Math.max(source.minZ(), cut.minZ());
        int ix1 = Math.min(source.maxX(), cut.maxX());
        int iz1 = Math.min(source.maxZ(), cut.maxZ());

        ArrayList<MapRequestRect> out = new ArrayList<>(4);
        if (source.minZ() < iz0) {
            out.add(new MapRequestRect(source.minX(), source.minZ(), source.maxX(), iz0 - 1));
        }
        if (iz1 < source.maxZ()) {
            out.add(new MapRequestRect(source.minX(), iz1 + 1, source.maxX(), source.maxZ()));
        }
        if (source.minX() < ix0) {
            out.add(new MapRequestRect(source.minX(), iz0, ix0 - 1, iz1));
        }
        if (ix1 < source.maxX()) {
            out.add(new MapRequestRect(ix1 + 1, iz0, source.maxX(), iz1));
        }
        return out;
    }

    public static List<MapRequestRect> prioritizeMissingRects(MapRequestRect target, List<MapRequestRect> loadedRects) {
        List<MapRequestRect> missing = missingRects(target, loadedRects);
        if (missing.isEmpty()) return List.of();
        if (missing.size() == 1) return missing;
        ArrayList<MapRequestRect> ordered = new ArrayList<>();
        for (MapRequestRect seed : splitIncrementalRequests(target)) {
            for (MapRequestRect candidate : missingRects(seed, loadedRects)) {
                List<MapRequestRect> fragments = List.of(candidate);
                for (MapRequestRect already : ordered) {
                    ArrayList<MapRequestRect> next = new ArrayList<>();
                    for (MapRequestRect fragment : fragments) {
                        next.addAll(subtract(fragment, already));
                    }
                    fragments = next;
                    if (fragments.isEmpty()) break;
                }
                ordered.addAll(fragments);
            }
        }
        for (MapRequestRect rect : missing) {
            List<MapRequestRect> fragments = List.of(rect);
            for (MapRequestRect already : ordered) {
                ArrayList<MapRequestRect> next = new ArrayList<>();
                for (MapRequestRect fragment : fragments) {
                    next.addAll(subtract(fragment, already));
                }
                fragments = next;
                if (fragments.isEmpty()) break;
            }
            ordered.addAll(fragments);
        }
        return ordered;
    }

    public static ResourceLocation syncDimensionAndRestoreCache(Minecraft mc,
                                                                ResourceLocation currentDimensionId,
                                                                Consumer<MapSnapshot> onCachedSnapshot) {
        ResourceLocation nextDimensionId = mc != null && mc.level != null ? mc.level.dimension().location() : null;
        if (nextDimensionId == null) {
            return currentDimensionId;
        }
        if (currentDimensionId == null || !nextDimensionId.equals(currentDimensionId)) {
            MapSnapshot cached = MapSnapshotCache.peek(nextDimensionId);
            if (cached != null && onCachedSnapshot != null) {
                onCachedSnapshot.accept(cached);
            }
            return nextDimensionId;
        }
        return currentDimensionId;
    }

    public static ServerLevel resolveSingleplayerLevel(Minecraft mc) {
        if (mc == null || mc.level == null) return null;
        MinecraftServer server = mc.getSingleplayerServer();
        if (server == null) return null;
        return server.getLevel(mc.level.dimension());
    }

    public static void requestTerrainTiles(Minecraft mc,
                                           SingleplayerTerrainTileManager terrainTiles,
                                           MapView view,
                                           int contentW,
                                           int contentH) {
        if (mc == null || terrainTiles == null || view == null) return;
        ServerLevel level = resolveSingleplayerLevel(mc);
        if (level == null) return;

        int cx = mc.player != null ? (int) Math.round(mc.player.getX()) : 0;
        int cz = mc.player != null ? (int) Math.round(mc.player.getZ()) : 0;
        int radiusBlocks = MapTileAoiLocator.dynamicPlanningRadiusBlocks();
        MapTileAoi aoi = new MapTileAoi(level.dimension().location(), cx, cz, radiusBlocks);
        terrainTiles.request(level, aoi, view, contentW, contentH);
    }
}
