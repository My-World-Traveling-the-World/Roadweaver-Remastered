/* 文件职责：按放置偏移还原结构起始区块，批量检查预测位置并保留待加载的候选。 */
package net.shiroha233.roadweaver.search;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.storage.ChunkScanAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

public final class StructureVerificationService {
    private StructureVerificationService() {}

    /** 按输入顺序检查；扫描器不可用时保留本批预测，取消和致命错误继续向上传播。 */
    public static List<StructureInfo> verifyPredictedStructures(ServerLevel level,
            List<StructureInfo> predicted) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())
                || !ConfigService.get().structurePredictionEnabled() || predicted == null || predicted.isEmpty()) {
            return List.of();
        }

        var chunkCache = level.getChunkSource();
        if (chunkCache == null) return new ArrayList<>(predicted);
        var server = level.getServer();
        if (server == null) return new ArrayList<>(predicted);

        ChunkScanAccess scanAccess;
        try {
            scanAccess = chunkCache.chunkScanner();
        } catch (Throwable t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            return new ArrayList<>(predicted);
        }

        var registryAccess = level.registryAccess();
        var generator = chunkCache.getGenerator();
        var state = chunkCache.getGeneratorState();
        var random = chunkCache.randomState();
        var source = generator.getBiomeSource();
        long seed = level.getSeed();
        var checker = new StructureCheck(scanAccess, registryAccess, server.getStructureManager(),
                level.dimension(), generator, random, level, source, seed, server.getFixerUpper());
        var registry = registryAccess.registryOrThrow(Registries.STRUCTURE);
        Map<ResourceLocation, Optional<PlacementRules>> rules = new HashMap<>();
        List<StructureInfo> result = new ArrayList<>();
        for (var info : predicted) {
            String name = info.structureId();
            var id = name == null || name.isEmpty() ? null : ResourceLocation.tryParse(name);
            if (id == null) {
                result.add(info);
                continue;
            }
            var resolved = rules.computeIfAbsent(id, key -> PlacementRules.resolve(key, registry, state));
            if (resolved.isEmpty() || resolved.get().keep(checker, info.pos())) result.add(info);
        }
        return result;
    }

    /** 同批复用结构及放置列表。未注册或缺少放置规则时，缓存空结果并保留预测。 */
    private record PlacementRules(Structure structure, List<StructurePlacement> placements) {
        static Optional<PlacementRules> resolve(ResourceLocation id, Registry<Structure> registry,
                ChunkGeneratorStructureState state) {
            var structure = registry.get(id);
            if (structure == null) return Optional.empty();
            var holder = registry.getHolder(id);
            if (holder.isEmpty()) return Optional.empty();
            var placements = state.getPlacementsForStructure(holder.get());
            if (placements.isEmpty()) return Optional.empty();
            return Optional.of(new PlacementRules(structure, placements));
        }

        boolean keep(StructureCheck checker, BlockPos locate) {
            return hasPossibleStart(placements, placement ->
                    checker.checkStart(startChunk(placement, locate), structure, placement, false));
        }
    }

    /** 只有每条规则均明确排除才能丢弃预测。仍有未知结果时由索引服务释放窗口，下轮重试。 */
    static boolean hasPossibleStart(List<StructurePlacement> placements,
            Function<StructurePlacement, StructureCheckResult> check) {
        RuntimeException failure = null;
        for (var placement : placements) {
            try {
                var result = check.apply(placement);
                if (result == StructureCheckResult.START_PRESENT
                        || result == StructureCheckResult.CHUNK_LOAD_NEEDED) return true;
            } catch (RuntimeException e) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(e);
                if (failure == null) failure = e;
            }
        }
        if (failure != null) throw failure;
        return false;
    }

    /** 核对村庄归属时沿用结构验证的定位偏移换算，支持自定义放置规则。 */
    public static boolean matchesStart(ServerLevel level, BlockPos endpoint,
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

    /** 先扣除定位偏移，再向下取整到实际起始区块，负坐标也遵循同一规则。 */
    static ChunkPos startChunk(StructurePlacement placement, BlockPos locatePos) {
        var offset = placement.getLocatePos(new ChunkPos(0, 0));
        return new ChunkPos(Math.floorDiv(locatePos.getX() - offset.getX(), 16),
                Math.floorDiv(locatePos.getZ() - offset.getZ(), 16));
    }
}
