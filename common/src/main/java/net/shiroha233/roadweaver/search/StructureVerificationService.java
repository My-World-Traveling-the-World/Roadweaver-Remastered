/* 文件职责：结构验证服务。 */
package net.shiroha233.roadweaver.search;

import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.core.Registry;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.storage.ChunkScanAccess;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.core.registries.Registries;
import net.shiroha233.roadweaver.config.ConfigService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 结构验证服务
 */
public final class StructureVerificationService {
    private StructureVerificationService() {}

    /**
     * 对一批预测结构点进行验证，返回通过验证的子集
     */
    public static List<StructureInfo> verifyPredictedStructures(ServerLevel level,
                                                                        List<StructureInfo> predicted) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())
                || !ConfigService.get().structurePredictionEnabled() || predicted == null || predicted.isEmpty()) {
            return List.of();
        }

        var source = level.getChunkSource();
        if (!(source instanceof ServerChunkCache)) {
            return new ArrayList<>(predicted);
        }
        ServerChunkCache chunkCache = (ServerChunkCache) source;
        var server = level.getServer();
        if (server == null) {
            return new ArrayList<>(predicted);
        }

        ChunkScanAccess scanAccess;
        try {
            scanAccess = chunkCache.chunkScanner();
        } catch (Throwable t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            return new ArrayList<>(predicted);
        }

        var registryAccess = level.registryAccess();
        ChunkGenerator generator = chunkCache.getGenerator();
        ChunkGeneratorStructureState generatorState = chunkCache.getGeneratorState();
        RandomState randomState = chunkCache.randomState();
        BiomeSource biomeSource = generator.getBiomeSource();
        long seed = level.getSeed();

        StructureCheck checker = new StructureCheck(
                scanAccess,
                registryAccess,
                server.getStructureManager(),
                level.dimension(),
                generator,
                randomState,
                level,
                biomeSource,
                seed,
                server.getFixerUpper()
        );

        Registry<Structure> structureRegistry = registryAccess.registryOrThrow(Registries.STRUCTURE);

        ArrayList<StructureInfo> result = new ArrayList<>();
        // 同批按结构ID复用注册项和放置列表，避免每个预测点重复解析。

        Map<ResourceLocation, Structure> structuresById = new HashMap<>();
        Map<ResourceLocation, List<StructurePlacement>> placementsById = new HashMap<>();
        Set<ResourceLocation> unverifiableIds = new HashSet<>();

        for (StructureInfo info : predicted) {
            String idStr = info.structureId();
            if (idStr == null || idStr.isEmpty()) {
                result.add(info);
                continue;
            }

            ResourceLocation rl = ResourceLocation.tryParse(idStr);
            if (rl == null) {
                result.add(info);
                continue;
            }
            if (unverifiableIds.contains(rl)) {
                result.add(info);
                continue;
            }

            Structure structure = structuresById.get(rl);
            if (structure == null) {
                structure = structureRegistry.get(rl);
                if (structure == null) {
                    unverifiableIds.add(rl);
                    result.add(info);
                    continue;
                }
                structuresById.put(rl, structure);
            }

            List<StructurePlacement> placements = placementsById.get(rl);
            if (placements == null) {
                var structureHolder = structureRegistry.getHolder(rl);
                if (structureHolder.isEmpty()) {
                    unverifiableIds.add(rl);
                    result.add(info);
                    continue;
                }
                placements = generatorState.getPlacementsForStructure(structureHolder.get());
                if (placements.isEmpty()) {
                    unverifiableIds.add(rl);
                    result.add(info);
                    continue;
                }
                placementsById.put(rl, placements);
            }

            boolean verified = false;
            for (StructurePlacement placement : placements) {
                ChunkPos chunkPos = startChunk(placement, info.pos());
                StructureCheckResult checkResult;
                try {
                    checkResult = checker.checkStart(chunkPos, structure, placement, false);
                } catch (Throwable t) {
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
                    continue;
                }

                if (checkResult == StructureCheckResult.START_PRESENT || checkResult == StructureCheckResult.CHUNK_LOAD_NEEDED) {
                    verified = true;
                    break;
                }
            }

            if (verified) {
                result.add(info);
            }
        }

        return result;
    }

    /** 核对村庄归属时沿用结构验证的定位偏移换算，支持自定义 placement。 */
    public static boolean matchesStart(ServerLevel level, net.minecraft.core.BlockPos endpoint,
                                       String structureId, long startChunkKey) {
        var id = ResourceLocation.tryParse(structureId);
        if (id == null) return false;
        var holder = level.registryAccess().registryOrThrow(Registries.STRUCTURE).getHolder(id);
        if (holder.isEmpty()) return false;
        var placements = level.getChunkSource().getGeneratorState().getPlacementsForStructure(holder.get());
        for (var placement : placements) {
            if (startChunk(placement, endpoint).toLong() == startChunkKey) return true;
        }
        return false;
    }

    /** 定位点含placement的平移偏移，验证需还原原结构起点区块。 */
    static ChunkPos startChunk(StructurePlacement placement, net.minecraft.core.BlockPos locatePos) {
        var offset = placement.getLocatePos(new ChunkPos(0, 0));
        return new ChunkPos(Math.floorDiv(locatePos.getX() - offset.getX(), 16),
                Math.floorDiv(locatePos.getZ() - offset.getZ(), 16));
    }
}
