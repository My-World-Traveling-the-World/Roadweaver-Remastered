/* 文件职责：地图快照的网络编解码。 */
package net.shiroha233.roadweaver.network;

import io.netty.buffer.ByteBufUtil;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapRequestRect;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.map.snapshot.MapRoadSurface;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.map.search.MapStructureSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * 地图快照编解码器
 */
public final class MapSnapshotCodec {
    private MapSnapshotCodec() {}

    // 为自定义载荷头与压缩开销留出余量，完整消息仍须装入 21 位帧。
    static final int MAX_PACKET_BYTES = 1 << 20;
    private static final int POSITION_BYTES = 3 * Integer.BYTES;
    private static final int ROAD_POINT_BYTES = POSITION_BYTES + 1;

    /** 地图保留整合包扩展高度，不能使用仅容纳 12 位 Y 的原版 BlockPos 压缩格式。 */
    static void writePosition(FriendlyByteBuf buf, BlockPos point) {
        buf.writeInt(point.getX());
        buf.writeInt(point.getY());
        buf.writeInt(point.getZ());
    }

    static BlockPos readPosition(FriendlyByteBuf buf) {
        return new BlockPos(buf.readInt(), buf.readInt(), buf.readInt());
    }

    /** 包号、通道、请求、批号、分片号和六个集合长度均按最宽的合法头部留足空间。 */
    static int dataBudget(ResourceLocation dimension) {
        int header = 5 + utfBytes(MapNetworkPayloads.PART.id().toString()) + utfBytes(dimension.toString())
                + 1 + 5 + utfBytes(MapLoadPhase.CONNECTIONS.name()) + 5 + Long.BYTES + 5 + 5 + 1 + 6 * 5;
        return MAX_PACKET_BYTES - header;
    }

    private static int utfBytes(String text) {
        int bytes = ByteBufUtil.utf8Bytes(text);
        return VarInt.getByteSize(bytes) + bytes;
    }

    private static int structureBytes(StructureInfo info, MapSnapshotPatch patch) {
        int source = patch.structureSources().getOrDefault(info.pos(), MapStructureSource.UNKNOWN.id());
        return POSITION_BYTES + 1 + (info.structureId() == null ? 0 : utfBytes(info.structureId()))
                + VarInt.getByteSize(source + 1);
    }

    private static int rectBytes(MapSnapshotPatch.LoadedRect loaded) {
        MapRequestRect rect = loaded.rect();
        return utfBytes(loaded.phase().name()) + VarInt.getByteSize(rect.minX()) + VarInt.getByteSize(rect.minZ())
                + VarInt.getByteSize(rect.maxX()) + VarInt.getByteSize(rect.maxZ());
    }

    private static int roadBytes(int count) {
        return Long.BYTES + VarInt.getByteSize(count) + ROAD_POINT_BYTES * count;
    }

    /** 小包直接使用既有载荷，大包依次传输删除项、替换项和覆盖范围。 */
    static List<Slice> split(ResourceLocation dimension, MapSnapshotPatch patch, boolean multipart) {
        int budget = dataBudget(dimension);
        if (fits(patch, budget)) return List.of(new Slice(false, patch));
        var slices = new ArrayList<Slice>();
        int removedEdges = 0, removedRoads = 0, structures = 0, edges = 0, roads = 0, rects = 0;
        int offset = 0;
        do {
            var space = new Space(budget);
            var oldEdges = space.take(patch.removedConnections(), removedEdges, MapSnapshotPatch.MAX_CONNECTIONS,
                    ignored -> 2 * POSITION_BYTES);
            removedEdges += oldEdges.size();
            var oldKeys = space.take(patch.removedRoadKeys(), removedRoads, MapSnapshotPatch.MAX_REMOVED_ROADS,
                    ignored -> Long.BYTES);
            removedRoads += oldKeys.size();
            var infos = space.take(patch.structures(), structures, MapSnapshotPatch.MAX_STRUCTURES,
                    info -> structureBytes(info, patch));
            structures += infos.size();
            var sources = new HashMap<BlockPos, Integer>();
            for (StructureInfo info : infos) {
                Integer source = patch.structureSources().get(info.pos());
                if (source != null) sources.put(info.pos(), source);
            }
            boolean deleted = removedEdges == patch.removedConnections().size() && removedRoads == patch.removedRoadKeys().size();
            var connections = space.take(patch.connections(), edges, deleted ? MapSnapshotPatch.MAX_CONNECTIONS : 0,
                    edge -> 2 * POSITION_BYTES + VarInt.getByteSize(edge.status().ordinal()));
            edges += connections.size();
            boolean continuation = offset > 0;
            var lines = new ArrayList<MapSnapshotPatch.RoadPolylinePatch>();
            int pointsLeft = MapSnapshotPatch.MAX_ROAD_POINTS;
            while (deleted && roads < patch.roads().size() && lines.size() < MapSnapshotPatch.MAX_ROADS) {
                var road = patch.roads().get(roads);
                int remaining = road.points().size() - offset;
                int limit = Math.min(pointsLeft, (space.bytes - Long.BYTES - 5) / ROAD_POINT_BYTES);
                // 能整条放入下一包的折线不在包尾切开。
                if (remaining > limit && space.bytes != budget) break;
                int count = Math.min(remaining, limit);
                if (remaining > count && !multipart) {
                    // 非分片接收方按键覆盖，单路超长时等距取点，保留两端和原键。
                    var sampled = new ArrayList<BlockPos>(count);
                    var surfaces = new ArrayList<MapRoadSurface>(count);
                    for (int i = 0; i < count; i++) {
                        int station = (int) ((long) i * (remaining - 1) / (count - 1));
                        sampled.add(road.points().get(station));
                        surfaces.add(road.surface(station));
                    }
                    lines.add(new MapSnapshotPatch.RoadPolylinePatch(road.key(), sampled, surfaces));
                    roads++;
                } else {
                    lines.add(count == road.points().size() ? road : road.slice(offset, offset + count));
                    offset += count;
                    if (offset == road.points().size()) {
                        roads++;
                        offset = 0;
                    }
                }
                space.bytes -= roadBytes(count);
                pointsLeft -= count;
                if (offset > 0) break;
            }
            boolean finished = deleted && structures == patch.structures().size()
                    && edges == patch.connections().size() && roads == patch.roads().size();
            var loaded = space.take(patch.loadedRects(), rects, finished ? MapSnapshotPatch.MAX_RECTS : 0,
                    MapSnapshotCodec::rectBytes);
            rects += loaded.size();
            var data = new MapSnapshotPatch(infos, sources, connections, lines, loaded, oldEdges, oldKeys);
            if (data.isEmpty()) throw new IllegalArgumentException("地图条目超过单包预算");
            slices.add(new Slice(continuation, data));
            if (finished && rects == patch.loadedRects().size()) return slices;
        } while (true);
    }

    record Slice(boolean continuesRoad, MapSnapshotPatch data) {}

    private static boolean fits(MapSnapshotPatch patch, int budget) {
        if (patch.structures().size() > MapSnapshotPatch.MAX_STRUCTURES
                || patch.connections().size() > MapSnapshotPatch.MAX_CONNECTIONS
                || patch.roads().size() > MapSnapshotPatch.MAX_ROADS
                || patch.loadedRects().size() > MapSnapshotPatch.MAX_RECTS
                || patch.removedConnections().size() > MapSnapshotPatch.MAX_CONNECTIONS
                || patch.removedRoadKeys().size() > MapSnapshotPatch.MAX_REMOVED_ROADS) return false;
        budget -= 2 * POSITION_BYTES * patch.removedConnections().size() + Long.BYTES * patch.removedRoadKeys().size();
        for (StructureInfo info : patch.structures()) budget -= structureBytes(info, patch);
        for (var edge : patch.connections()) budget -= 2 * POSITION_BYTES + VarInt.getByteSize(edge.status().ordinal());
        for (var rect : patch.loadedRects()) budget -= rectBytes(rect);
        int pointsLeft = MapSnapshotPatch.MAX_ROAD_POINTS;
        for (var road : patch.roads()) {
            int count = road.points().size();
            if (count > pointsLeft) return false;
            pointsLeft -= count;
            budget -= roadBytes(count);
        }
        return budget >= 0;
    }

    private static final class Space {
        private int bytes;

        private Space(int bytes) {
            this.bytes = bytes;
        }

        private <T> List<T> take(List<T> entries, int start, int maxCount, ToIntFunction<T> size) {
            int end = start;
            while (end < entries.size() && end - start < maxCount) {
                int next = size.applyAsInt(entries.get(end));
                if (next > bytes) break;
                bytes -= next;
                end++;
            }
            return entries.subList(start, end);
        }
    }

    public static void write(FriendlyByteBuf buf, MapSnapshot s) {
        List<BlockPos> structures = s.structures();
        List<StructureConnection> conns = s.connections();
        
        buf.writeVarInt(structures.size());
        for (BlockPos p : structures) {
            writePosition(buf, p);
        }
        
        for (BlockPos p : structures) {
            String name = s.structureName(p);
            boolean has = name != null;
            buf.writeBoolean(has);
            if (has) {
                buf.writeUtf(name);
            }
            buf.writeVarInt(s.structureSource(p) + 1);
        }
        
        buf.writeVarInt(conns.size());
        for (StructureConnection c : conns) {
            writePosition(buf, c.from());
            writePosition(buf, c.to());
            buf.writeVarInt(c.status().ordinal());
        }
        
        List<MapSnapshotPatch.RoadPolylinePatch> roads = s.roadPatches();
        buf.writeVarInt(roads.size());
        for (MapSnapshotPatch.RoadPolylinePatch road : roads) {
            writeRoad(buf, road);
        }
    }

    public static MapSnapshot read(FriendlyByteBuf buf) {
        int sc = readCount(buf, MapSnapshotPatch.MAX_STRUCTURES, "structures");
        List<BlockPos> structures = new ArrayList<>(sc);
        for (int i = 0; i < sc; i++) {
            structures.add(readPosition(buf));
        }
        
        List<StructureInfo> infos = new ArrayList<>(sc);
        Map<BlockPos, Integer> sourceBuilder = new HashMap<>();
        for (int i = 0; i < sc; i++) {
            boolean has = buf.readBoolean();
            if (has) {
                String id = buf.readUtf(256);
                infos.add(new StructureInfo(structures.get(i), id));
            }
            sourceBuilder.put(structures.get(i), buf.readVarInt() - 1);
        }
        
        int cc = readCount(buf, MapSnapshotPatch.MAX_CONNECTIONS, "connections");
        List<StructureConnection> conns = new ArrayList<>(cc);
        for (int i = 0; i < cc; i++) {
            BlockPos a = readPosition(buf);
            BlockPos b = readPosition(buf);
            int ord = buf.readVarInt();
            ConnectionStatus[] statuses = ConnectionStatus.values();
            ConnectionStatus st = ord >= 0 && ord < statuses.length ? statuses[ord] : ConnectionStatus.FAILED;
            conns.add(new StructureConnection(a, b, st));
        }
        
        int rp = readCount(buf, MapSnapshotPatch.MAX_ROADS, "road polylines");
        List<MapSnapshotPatch.RoadPolylinePatch> roads = new ArrayList<>(rp);
        int remainingRoadPoints = MapSnapshotPatch.MAX_ROAD_POINTS;
        for (int i = 0; i < rp; i++) {
            long key = buf.readLong();
            int pc = readCount(buf, remainingRoadPoints, "road points");
            remainingRoadPoints -= pc;
            roads.add(readRoad(buf, key, pc));
        }

        return MapSnapshot.withRoadPatches(structures, conns, infos, roads, sourceBuilder);
    }

    public static void writePatch(FriendlyByteBuf buf, MapSnapshotPatch patch) {
        if (patch == null) patch = MapSnapshotPatch.empty();

        buf.writeVarInt(patch.structures().size());
        for (StructureInfo info : patch.structures()) {
            writePosition(buf, info.pos());
            String id = info.structureId();
            buf.writeBoolean(id != null);
            if (id != null) buf.writeUtf(id);
            buf.writeVarInt(patch.structureSources().getOrDefault(info.pos(), MapStructureSource.UNKNOWN.id()) + 1);
        }

        buf.writeVarInt(patch.connections().size());
        for (StructureConnection connection : patch.connections()) {
            writePosition(buf, connection.from());
            writePosition(buf, connection.to());
            buf.writeVarInt(connection.status().ordinal());
        }

        buf.writeVarInt(patch.roads().size());
        for (MapSnapshotPatch.RoadPolylinePatch road : patch.roads()) {
            writeRoad(buf, road);
        }

        buf.writeVarInt(patch.loadedRects().size());
        for (MapSnapshotPatch.LoadedRect loadedRect : patch.loadedRects()) {
            buf.writeUtf(loadedRect.phase().name());
            MapRequestRect rect = loadedRect.rect();
            buf.writeVarInt(rect.minX());
            buf.writeVarInt(rect.minZ());
            buf.writeVarInt(rect.maxX());
            buf.writeVarInt(rect.maxZ());
        }

        buf.writeVarInt(patch.removedConnections().size());
        for (StructureConnection connection : patch.removedConnections()) {
            writePosition(buf, connection.from());
            writePosition(buf, connection.to());
        }

        buf.writeVarInt(patch.removedRoadKeys().size());
        for (Long key : patch.removedRoadKeys()) buf.writeLong(key);
    }

    public static MapSnapshotPatch readPatch(FriendlyByteBuf buf) {
        return readPatch(buf, false);
    }

    static MapSnapshotPatch readPatch(FriendlyByteBuf buf, boolean snapshot) {
        int sc = readCount(buf, MapSnapshotPatch.MAX_STRUCTURES, "patch structures");
        List<StructureInfo> structures = new ArrayList<>(sc);
        Map<BlockPos, Integer> structureSources = new HashMap<>();
        for (int i = 0; i < sc; i++) {
            BlockPos pos = readPosition(buf);
            boolean hasId = buf.readBoolean();
            String id = hasId ? buf.readUtf(256) : (snapshot ? null : "unknown");
            structures.add(new StructureInfo(pos, id));
            structureSources.put(pos, buf.readVarInt() - 1);
        }

        int cc = readCount(buf, MapSnapshotPatch.MAX_CONNECTIONS, "patch connections");
        List<StructureConnection> connections = new ArrayList<>(cc);
        for (int i = 0; i < cc; i++) {
            BlockPos from = readPosition(buf);
            BlockPos to = readPosition(buf);
            int ordinal = buf.readVarInt();
            ConnectionStatus[] statuses = ConnectionStatus.values();
            if (ordinal < 0 || ordinal >= statuses.length) throw new DecoderException("invalid connection status: " + ordinal);
            ConnectionStatus status = statuses[ordinal];
            connections.add(new StructureConnection(from, to, status));
        }

        int rc = readCount(buf, MapSnapshotPatch.MAX_ROADS, "patch roads");
        List<MapSnapshotPatch.RoadPolylinePatch> roads = new ArrayList<>(rc);
        int remainingRoadPoints = MapSnapshotPatch.MAX_ROAD_POINTS;
        for (int i = 0; i < rc; i++) {
            long key = buf.readLong();
            int pc = readCount(buf, remainingRoadPoints, "patch road points");
            remainingRoadPoints -= pc;
            roads.add(readRoad(buf, key, pc));
        }

        int lc = readCount(buf, MapSnapshotPatch.MAX_RECTS, "loaded rects");
        List<MapSnapshotPatch.LoadedRect> loadedRects = new ArrayList<>(lc);
        for (int i = 0; i < lc; i++) {
            MapLoadPhase phase = MapLoadPhase.valueOf(buf.readUtf());
            int minX = buf.readVarInt();
            int minZ = buf.readVarInt();
            int maxX = buf.readVarInt();
            int maxZ = buf.readVarInt();
            loadedRects.add(new MapSnapshotPatch.LoadedRect(
                    phase,
                    new MapRequestRect(minX, minZ, maxX, maxZ)));
        }

        int removedCount = readCount(buf, MapSnapshotPatch.MAX_CONNECTIONS, "removed patch connections");
        List<StructureConnection> removedConnections = new ArrayList<>(removedCount);
        for (int i = 0; i < removedCount; i++) {
            removedConnections.add(new StructureConnection(
                    readPosition(buf), readPosition(buf), ConnectionStatus.FAILED));
        }

        int removedRoadCount = readCount(buf, MapSnapshotPatch.MAX_REMOVED_ROADS, "removed patch roads");
        List<Long> removedRoadKeys = new ArrayList<>(removedRoadCount);
        for (int i = 0; i < removedRoadCount; i++) removedRoadKeys.add(buf.readLong());

        return new MapSnapshotPatch(structures, structureSources, connections, roads, loadedRects,
                removedConnections, removedRoadKeys);
    }

    private static void writeRoad(FriendlyByteBuf buf, MapSnapshotPatch.RoadPolylinePatch road) {
        buf.writeLong(road.key());
        buf.writeVarInt(road.points().size());
        for (int i = 0; i < road.points().size(); i++) {
            writePosition(buf, road.points().get(i));
            buf.writeByte(road.surface(i).wireId());
        }
    }

    private static MapSnapshotPatch.RoadPolylinePatch readRoad(FriendlyByteBuf buf, long key, int count) {
        var points = new ArrayList<BlockPos>(count);
        var surfaces = new ArrayList<MapRoadSurface>(count);
        for (int i = 0; i < count; i++) {
            points.add(readPosition(buf));
            try {
                surfaces.add(MapRoadSurface.fromWire(buf.readUnsignedByte()));
            } catch (IllegalArgumentException invalid) {
                throw new DecoderException(invalid);
            }
        }
        return new MapSnapshotPatch.RoadPolylinePatch(key, points, surfaces);
    }

    private static int readCount(FriendlyByteBuf buf, int max, String label) {
        int count = buf.readVarInt();
        if (count < 0 || count > max) {
            throw new DecoderException(label + " count out of range: " + count);
        }
        return count;
    }
}
