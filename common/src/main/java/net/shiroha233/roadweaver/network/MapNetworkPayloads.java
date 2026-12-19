/* 文件职责：定义道路地图客户端与服务端之间的网络载荷。 */
package net.shiroha233.roadweaver.network;

import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.map.search.MapSearchResult;
import net.shiroha233.roadweaver.map.search.MapStructureSearchService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class MapNetworkPayloads {

    public static final CustomPacketPayload.Type<MapRequestRectPayload> REQ_RECT = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_request_rect_surface_3d"));
    public static final CustomPacketPayload.Type<MapSnapshotPayload> SNAP = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_snapshot_surface_3d"));
    public static final CustomPacketPayload.Type<MapPatchPayload> PATCH = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_patch_surface_3d"));
    public static final CustomPacketPayload.Type<MapPartPayload> PART = new CustomPacketPayload.Type<>(
            ResourceLocation.fromNamespaceAndPath("roadweaver", "map_snapshot_part_surface_3d"));
    private static final AtomicLong NEXT_BATCH = new AtomicLong();
    public static final CustomPacketPayload.Type<MapTeleportPayload> TP_REQ = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_teleport"));
    public static final CustomPacketPayload.Type<MapTeleportAckPayload> TP_ACK = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_teleport_ack"));
    public static final CustomPacketPayload.Type<MapManualConnectPayload> MAN_REQ = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_manual_connect"));
    public static final CustomPacketPayload.Type<MapDeleteConnectionPayload> DELETE_REQ = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_delete_connection"));
    public static final CustomPacketPayload.Type<MapAccessSyncPayload> ACCESS_SYNC = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_access_sync"));
    public static final CustomPacketPayload.Type<MapSearchRequestPayload> SEARCH_REQ = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_search_request"));
    public static final CustomPacketPayload.Type<MapSearchResponsePayload> SEARCH_RESP = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_search_response_3d"));

    public record MapRequestRectPayload(int requestSeq,
                                        ResourceLocation dimension,
                                        MapLoadPhase phase,
                                        int responseIndex,
                                        int minX,
                                        int minZ,
                                        int maxX,
                                        int maxZ) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapRequestRectPayload> CODEC = StreamCodec.of(
            (buf, val) -> {
                buf.writeVarInt(val.requestSeq);
                buf.writeResourceLocation(val.dimension);
                buf.writeUtf(val.phase.name());
                buf.writeVarInt(val.responseIndex);
                buf.writeVarInt(val.minX);
                buf.writeVarInt(val.minZ);
                buf.writeVarInt(val.maxX);
                buf.writeVarInt(val.maxZ);
            },
            buf -> new MapRequestRectPayload(
                buf.readVarInt(),
                buf.readResourceLocation(),
                MapLoadPhase.valueOf(buf.readUtf()),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt()
            )
        );
        @Override public Type<MapRequestRectPayload> type() { return REQ_RECT; }
    }

    public record MapSnapshotPayload(int requestSeq,
                                     ResourceLocation dimension,
                                     MapLoadPhase phase,
                                     int responseIndex,
                                     MapSnapshot snapshot) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapSnapshotPayload> CODEC = StreamCodec.of(
            (buf, val) -> {
                buf.writeVarInt(val.requestSeq);
                buf.writeResourceLocation(val.dimension);
                buf.writeUtf(val.phase.name());
                buf.writeVarInt(val.responseIndex);
                MapSnapshotCodec.write(buf, val.snapshot);
            },
            buf -> new MapSnapshotPayload(
                buf.readVarInt(),
                buf.readResourceLocation(),
                MapLoadPhase.valueOf(buf.readUtf()),
                buf.readVarInt(),
                MapSnapshotCodec.read(buf)
            )
        );
        @Override public Type<MapSnapshotPayload> type() { return SNAP; }
    }

    /** 只通知道路图层已变，避免大型折线更新受分段数限制。 */
    public static final CustomPacketPayload.Type<MapRoadsChangedPayload> ROADS_CHANGED =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_roads_changed"));

    public record MapRoadsChangedPayload(ResourceLocation dimension) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapRoadsChangedPayload> CODEC = StreamCodec.of(
                (buffer, payload) -> buffer.writeResourceLocation(payload.dimension()),
                buffer -> new MapRoadsChangedPayload(buffer.readResourceLocation()));
        @Override public Type<MapRoadsChangedPayload> type() { return ROADS_CHANGED; }
    }

    public record MapPatchPayload(ResourceLocation dimension, MapSnapshotPatch patch) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapPatchPayload> CODEC = StreamCodec.of(
            (buf, val) -> {
                buf.writeResourceLocation(val.dimension);
                MapSnapshotCodec.writePatch(buf, val.patch);
            },
            buf -> new MapPatchPayload(buf.readResourceLocation(), MapSnapshotCodec.readPatch(buf))
        );
        @Override public Type<MapPatchPayload> type() { return PATCH; }
    }

    /** 仅在对端声明分包通道且响应超过单包预算时发送。增量没有请求头。 */
    public record MapPartPayload(ResourceLocation dimension, int requestSeq, MapLoadPhase phase,
                                 int responseIndex, MapSnapshotPatch.Part part) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapPartPayload> CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeResourceLocation(value.dimension);
                    buf.writeBoolean(value.phase != null);
                    if (value.phase != null) {
                        buf.writeVarInt(value.requestSeq);
                        buf.writeUtf(value.phase.name());
                        buf.writeVarInt(value.responseIndex);
                    }
                    buf.writeLong(value.part.batch());
                    buf.writeVarInt(value.part.index());
                    buf.writeVarInt(value.part.count());
                    buf.writeBoolean(value.part.continuesRoad());
                    MapSnapshotCodec.writePatch(buf, value.part.data());
                },
                buf -> {
                    if (buf.readableBytes() > MapSnapshotCodec.MAX_PACKET_BYTES) {
                        throw new DecoderException("地图分包超过字节上限");
                    }
                    ResourceLocation dimension = buf.readResourceLocation();
                    boolean snapshot = buf.readBoolean();
                    int seq = snapshot ? buf.readVarInt() : 0;
                    MapLoadPhase phase = snapshot ? MapLoadPhase.valueOf(buf.readUtf(32)) : null;
                    int responseIndex = snapshot ? buf.readVarInt() : 0;
                    try {
                        var part = new MapSnapshotPatch.Part(buf.readLong(), buf.readVarInt(), buf.readVarInt(),
                                buf.readBoolean(), MapSnapshotCodec.readPatch(buf, snapshot));
                        return new MapPartPayload(dimension, seq, phase, responseIndex, part);
                    } catch (IllegalArgumentException invalid) {
                        throw new DecoderException("无效地图分包", invalid);
                    }
                });

        @Override public Type<MapPartPayload> type() { return PART; }
    }

    /** 旧端及超过整批组装上限的快照只用第一包清理矩形，其余内容沿用可叠加的增量通道。 */
    public static List<CustomPacketPayload> snapshotPackets(MapSnapshotPayload response, boolean multipart) {
        MapSnapshotPatch data = response.snapshot.asPatch();
        var slices = MapSnapshotCodec.split(response.dimension, data, multipart);
        if (slices.size() == 1 && slices.getFirst().data() == data) return List.of(response);
        if (multipart && slices.size() <= MapSnapshotPatch.Part.MAX_PARTS) {
            return parts(response.dimension, response.requestSeq, response.phase, response.responseIndex, slices);
        }
        slices = independentSlices(response.dimension, data, slices);
        var result = new ArrayList<CustomPacketPayload>(slices.size());
        result.add(new MapSnapshotPayload(response.requestSeq, response.dimension, response.phase,
                response.responseIndex, MapSnapshot.fromPatch(slices.getFirst().data())));
        for (int i = 1; i < slices.size(); i++) result.add(new MapPatchPayload(response.dimension, slices.get(i).data()));
        return result;
    }

    /** 删除键可以跨包，所有删除必须早于同键的新折线到达旧端。 */
    public static List<CustomPacketPayload> patchPackets(ResourceLocation dimension, MapSnapshotPatch patch,
                                                         boolean multipart) {
        var slices = MapSnapshotCodec.split(dimension, patch, multipart);
        if (multipart && slices.size() > 1 && slices.size() <= MapSnapshotPatch.Part.MAX_PARTS) {
            return parts(dimension, 0, null, 0, slices);
        }
        slices = independentSlices(dimension, patch, slices);
        return slices.stream().<CustomPacketPayload>map(slice -> new MapPatchPayload(dimension, slice.data())).toList();
    }

    /** 独立增量按键覆盖。只有单条折线横跨多个包时，才需要按旧端规则重新采样。 */
    private static List<MapSnapshotCodec.Slice> independentSlices(ResourceLocation dimension, MapSnapshotPatch data,
                                                                  List<MapSnapshotCodec.Slice> slices) {
        if (slices.size() > MapSnapshotPatch.Part.MAX_PARTS
                && slices.stream().anyMatch(MapSnapshotCodec.Slice::continuesRoad)) {
            return MapSnapshotCodec.split(dimension, data, false);
        }
        return slices;
    }

    private static List<CustomPacketPayload> parts(ResourceLocation dimension, int seq, MapLoadPhase phase,
                                                   int responseIndex, List<MapSnapshotCodec.Slice> slices) {
        long batch = NEXT_BATCH.incrementAndGet();
        var result = new ArrayList<CustomPacketPayload>(slices.size());
        for (int i = 0; i < slices.size(); i++) {
            var slice = slices.get(i);
            var part = new MapSnapshotPatch.Part(batch, i, slices.size(), slice.continuesRoad(), slice.data());
            result.add(new MapPartPayload(dimension, seq, phase, responseIndex, part));
        }
        return result;
    }

    public record MapTeleportPayload(int x, int y, int z) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapTeleportPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, MapTeleportPayload::x,
            ByteBufCodecs.VAR_INT, MapTeleportPayload::y,
            ByteBufCodecs.VAR_INT, MapTeleportPayload::z,
            MapTeleportPayload::new
        );
        @Override public Type<MapTeleportPayload> type() { return TP_REQ; }
    }

    public record MapTeleportAckPayload(boolean success, int x, int y, int z) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapTeleportAckPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, MapTeleportAckPayload::success,
            ByteBufCodecs.VAR_INT, MapTeleportAckPayload::x,
            ByteBufCodecs.VAR_INT, MapTeleportAckPayload::y,
            ByteBufCodecs.VAR_INT, MapTeleportAckPayload::z,
            MapTeleportAckPayload::new
        );
        @Override public Type<MapTeleportAckPayload> type() { return TP_ACK; }
    }

    public record MapManualConnectPayload(BlockPos from, BlockPos to) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapManualConnectPayload> CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, MapManualConnectPayload::from,
            BlockPos.STREAM_CODEC, MapManualConnectPayload::to,
            MapManualConnectPayload::new
        );
        @Override public Type<MapManualConnectPayload> type() { return MAN_REQ; }
    }

    public record MapDeleteConnectionPayload(BlockPos from, BlockPos to) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapDeleteConnectionPayload> CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, MapDeleteConnectionPayload::from,
            BlockPos.STREAM_CODEC, MapDeleteConnectionPayload::to,
            MapDeleteConnectionPayload::new
        );
        @Override public Type<MapDeleteConnectionPayload> type() { return DELETE_REQ; }
    }

    // 独立通道只下发周目标识；笔记正文和玩家别名不经过网络。
    public static final CustomPacketPayload.Type<MapWorldIdPayload> MAP_WORLD_ID =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("roadweaver", "map_world_id"));

    public record MapWorldIdPayload(java.util.UUID id) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapWorldIdPayload> CODEC = StreamCodec.of(
                (buf, value) -> buf.writeUUID(value.id()), buf -> new MapWorldIdPayload(buf.readUUID()));
        @Override public Type<MapWorldIdPayload> type() { return MAP_WORLD_ID; }
    }

    public record MapAccessSyncPayload(boolean allowed) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapAccessSyncPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, MapAccessSyncPayload::allowed,
            MapAccessSyncPayload::new
        );
        @Override public Type<MapAccessSyncPayload> type() { return ACCESS_SYNC; }
    }

    public record MapSearchRequestPayload(int requestSeq,
                                          ResourceLocation dimension,
                                          String query) implements CustomPacketPayload {
        public static final StreamCodec<FriendlyByteBuf, MapSearchRequestPayload> CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeVarInt(value.requestSeq);
                    buf.writeResourceLocation(value.dimension);
                    buf.writeUtf(value.query, MapStructureSearchService.MAX_QUERY_LENGTH);
                },
                buf -> new MapSearchRequestPayload(
                        buf.readVarInt(),
                        buf.readResourceLocation(),
                        buf.readUtf(MapStructureSearchService.MAX_QUERY_LENGTH))
        );

        @Override public Type<MapSearchRequestPayload> type() { return SEARCH_REQ; }
    }

    public record MapSearchResponsePayload(int requestSeq,
                                           ResourceLocation dimension,
                                           boolean success,
                                           List<MapSearchResult> results) implements CustomPacketPayload {
        public MapSearchResponsePayload {
            results = results == null ? List.of() : List.copyOf(results);
        }

        public static final StreamCodec<FriendlyByteBuf, MapSearchResponsePayload> CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeVarInt(value.requestSeq);
                    buf.writeResourceLocation(value.dimension);
                    buf.writeBoolean(value.success);
                    int count = Math.min(value.results.size(), MapStructureSearchService.MAX_RESULTS);
                    buf.writeVarInt(count);
                    for (int i = 0; i < count; i++) {
                        MapSearchResult result = value.results.get(i);
                        MapSnapshotCodec.writePosition(buf, result.pos());
                        buf.writeUtf(result.structureId(), 256);
                        buf.writeVarInt(result.source() + 1);
                    }
                },
                buf -> {
                    int requestSeq = buf.readVarInt();
                    ResourceLocation dimension = buf.readResourceLocation();
                    boolean success = buf.readBoolean();
                    int count = buf.readVarInt();
                    if (count < 0 || count > MapStructureSearchService.MAX_RESULTS) {
                        throw new DecoderException("search result count out of range: " + count);
                    }
                    ArrayList<MapSearchResult> results = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        results.add(new MapSearchResult(
                                MapSnapshotCodec.readPosition(buf),
                                buf.readUtf(256),
                                buf.readVarInt() - 1));
                    }
                    return new MapSearchResponsePayload(requestSeq, dimension, success, results);
                }
        );

        @Override public Type<MapSearchResponsePayload> type() { return SEARCH_RESP; }
    }

}
