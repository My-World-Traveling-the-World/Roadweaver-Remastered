/* 文件职责：注册 Fabric 旧存档迁移所需的世界附件和主世界地图权限。 */
package net.shiroha233.roadweaver.persistence.attachments;

import com.mojang.serialization.Codec;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.map.permission.MapAccessPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** 类初始化时按原存档键注册。结构、连接和规划网格由 FabricWorldDataProvider 迁移到文件存储。 */
public class WorldDataAttachment {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoadConstants.MOD_ID);

    public static final AttachmentType<List<StructureConnection>> CONNECTED_STRUCTURES = AttachmentRegistry.createPersistent(
            ResourceLocation.fromNamespaceAndPath(RoadConstants.MOD_ID, "connected_villages"),
            Codec.list(StructureConnection.CODEC)
    );

    public static final AttachmentType<StructureLocationData> STRUCTURE_LOCATIONS = AttachmentRegistry.createPersistent(
            ResourceLocation.fromNamespaceAndPath(RoadConstants.MOD_ID, "village_locations"),
            StructureLocationData.CODEC
    );

    public static final AttachmentType<java.util.Set<Long>> PLANNED_TILE_KEYS = AttachmentRegistry.createPersistent(
            ResourceLocation.fromNamespaceAndPath(RoadConstants.MOD_ID, "planned_tiles"),
            Codec.list(Codec.LONG).xmap(HashSet::new, ArrayList::new)
    );

    public static final AttachmentType<java.util.Map<Long, Long>> PLANNED_TILE_CENTERS = AttachmentRegistry.createPersistent(
            ResourceLocation.fromNamespaceAndPath(RoadConstants.MOD_ID, "planned_tile_centers"),
            Codec.unboundedMap(Codec.STRING, Codec.LONG).xmap(
                    m -> {
                        java.util.HashMap<Long, Long> out = new java.util.HashMap<>();
                        for (java.util.Map.Entry<String, Long> e : m.entrySet()) {
                            try {
                                out.put(Long.parseLong(e.getKey()), e.getValue());
                            } catch (NumberFormatException ignored) {}
                        }
                        return out;
                    },
                    m -> {
                        java.util.HashMap<String, Long> out = new java.util.HashMap<>();
                        for (java.util.Map.Entry<Long, Long> e : m.entrySet()) {
                            out.put(Long.toString(e.getKey()), e.getValue());
                        }
                        return out;
                    }
            )
    );

    /** 地图权限仍从主世界附件直接读写，存档键和策略编解码器由新旧世界共用。 */
    public static final AttachmentType<MapAccessPolicy> MAP_ACCESS_POLICY = AttachmentRegistry.createPersistent(
            ResourceLocation.fromNamespaceAndPath(RoadConstants.MOD_ID, "map_access_policy"),
            MapAccessPolicy.CODEC
    );

    public static void registerWorldDataAttachment() {
        LOGGER.info("【注册世界道路数据附加项】 " + "Registering WorldData attachment");
    }
}
