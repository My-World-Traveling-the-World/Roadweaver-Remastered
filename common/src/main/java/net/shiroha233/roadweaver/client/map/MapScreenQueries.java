/* 文件职责：地图界面要问世界的几个只读问题 —— 采样会话与原版出生点。 */
package net.shiroha233.roadweaver.client.map;


import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessionSnapshot;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;

/**
 * 地图界面对世界的只读查询。
 *
 * <p>全是「问一句、拿一个值」的短路查询，没有任何副作用。
 * 拆出来的好处是界面类不用再惦记这些 null 检查的组合。</p>
 */
public final class MapScreenQueries {

    private MapScreenQueries() {}

    /** 当前单机世界的地形采样会话快照；非单机或未开始采样时为 null。 */
    public static TerrainSamplingSessionSnapshot terrainSamplingSession(Minecraft minecraft) {
        if (minecraft == null) return null;
        ServerLevel level = MapViewportController.resolveSingleplayerLevel(minecraft);
        if (level == null) return null;
        return TerrainSamplingSessions.forLevel(level).snapshot();
    }

    /**
     * 原版出生点。
     *
     * <p>先问单机服务端（权威值），再退回客户端世界（联机只有这个）。
     * 都拿不到就返回 null，由调用方决定怎么处理。</p>
     */
    public static BlockPos resolveSpawn(Minecraft mc) {
        if (mc == null) return null;
        BlockPos spawn = null;
        MinecraftServer server = mc.getSingleplayerServer();
        if (server != null) {
            ServerLevel level = server.getLevel(Level.OVERWORLD);
            if (level != null) {
                spawn = level.getSharedSpawnPos();
            }
        }
        if (spawn == null && mc.level != null) {
            spawn = mc.level.getSharedSpawnPos();
        }
        return spawn;
    }
}
