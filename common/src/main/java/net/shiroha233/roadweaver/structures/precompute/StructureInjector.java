/* 文件职责：结构注入器。 */
package net.shiroha233.roadweaver.structures.precompute;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.core.Registry;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.core.registries.Registries;
import net.shiroha233.roadweaver.structures.pieces.SimpleTemplatePiece;
import net.shiroha233.roadweaver.structures.types.RoadsideStructure;
import net.shiroha233.roadweaver.structures.types.RoadsideVillageStructure;
import net.shiroha233.roadweaver.structures.types.SpawnCabinStructure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 结构注入器
 */
public final class StructureInjector {
    private static final java.util.Map<ServerLevel, WorldRetries> RETRIES = new java.util.WeakHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong RETRIES_EXHAUSTED = new java.util.concurrent.atomic.AtomicLong();

    /** 本进程已用尽三次注入机会的条目总数，待办仍保留在磁盘。 */
    public static long retryExhaustedCount() { return RETRIES_EXHAUSTED.get(); }

    private static final class WorldRetries {
        final RetryBudget<PendingRoadsideStructure> structures = new RetryBudget<>();
        final RetryBudget<PendingRoadsideVillage> villages = new RetryBudget<>();
    }

    /** 每个世界内每项最多尝试三次，失败项仍留在磁盘，下次开档可以重新尝试。 */
    static final class RetryBudget<T> {
        private final java.util.Map<T, Integer> failures = new java.util.HashMap<>();
        synchronized boolean available(T item) { return failures.getOrDefault(item, 0) < 3; }
        synchronized void failed(T item) {
            if (failures.merge(item, 1, Integer::sum) == 3) RETRIES_EXHAUSTED.incrementAndGet();
        }
        synchronized void succeeded(T item) { failures.remove(item); }
    }

    private static WorldRetries retries(ServerLevel level) {
        synchronized (RETRIES) { return RETRIES.computeIfAbsent(level, ignored -> new WorldRetries()); }
    }

    private StructureInjector() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/StructureInjector");

    public static void injectPendingStructures(ServerLevel level, ChunkAccess chunk) {
        if (level == null || chunk == null || !Level.OVERWORLD.equals(level.dimension())) return;
        injectSimplePendingStructures(level, chunk);
        injectRoadsideVillages(level, chunk);
    }

    private static void injectSimplePendingStructures(ServerLevel level, ChunkAccess chunk) {
        ChunkPos chunkPos = chunk.getPos();
        List<PendingRoadsideStructure> pending = PendingStructureStorage.getPendingStructures(level, chunkPos);
        if (pending.isEmpty()) {
            return;
        }

        Registry<Structure> structureRegistry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        StructureManager structureManager = level.structureManager();
        StructureTemplateManager templateManager = level.getStructureManager();

        injectBatch(pending, item -> structureRegistry.get(item.structureId()),
            (pendingStructure, structure) -> {
                SimpleTemplatePiece piece;
                if (structure instanceof RoadsideStructure roadsideStructure) {
                    piece = new SimpleTemplatePiece(
                        templateManager,
                        roadsideStructure.templateId(),
                        pendingStructure.anchor(),
                        pendingStructure.rotation(),
                        Mirror.NONE,
                        roadsideStructure.mobSpawns(),
                        roadsideStructure.lootConfigs()
                    );
                } else if (structure instanceof SpawnCabinStructure spawnCabin) {
                    piece = new SimpleTemplatePiece(
                        templateManager,
                        spawnCabin.templateId(),
                        pendingStructure.anchor(),
                        pendingStructure.rotation(),
                        Mirror.NONE
                    );
                } else {
                    LOGGER.warn("【结构类型不支持，跳过注入】 " + "Structure {} is not a supported type, skipping", pendingStructure.structureId());
                    return false;
                }

                StructureStart start = new StructureStart(
                    structure,
                    chunkPos,
                    0,
                    new PiecesContainer(List.of(piece))
                );

                SectionPos sectionPos = SectionPos.of(chunkPos, 0);
                structureManager.setStartForStructure(sectionPos, structure, start, chunk);
                return true;
            }, item -> LOGGER.warn("【注册表中找不到结构，跳过注入】 " + "Structure {} not found in registry, skipping", item.structureId()),
            (item, error) -> LOGGER.error("【结构注入失败】 " + "Failed to inject structure {} at {}", item.structureId(), item.anchor(), error),
            items -> PendingStructureStorage.consume(level, chunkPos, items), retries(level).structures, "structure", chunkPos);
    }

    private static void injectRoadsideVillages(ServerLevel level, ChunkAccess chunk) {
        ChunkPos chunkPos = chunk.getPos();
        List<PendingRoadsideVillage> villages = PendingRoadsideVillageStorage.getPendingVillages(level, chunkPos);
        if (villages.isEmpty()) {
            return;
        }

        Registry<Structure> structureRegistry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        StructureManager structureManager = level.structureManager();
        StructureTemplateManager templateManager = level.getStructureManager();
        SectionPos sectionPos = SectionPos.of(chunkPos, 0);
        injectBatch(villages, item -> structureRegistry.get(item.structureId()),
            (village, structure) -> {
                if (!(structure instanceof RoadsideVillageStructure)) {
                    LOGGER.warn("【沿路村庄结构不可用】 " + "Roadside village structure {} is not available", village.structureId());
                    return false;
                }

                List<PoolElementStructurePiece> pieces = RoadsideVillageJigsawPlanner.createPieces(level, village, templateManager);
                if (pieces.isEmpty()) {
                    LOGGER.debug("【沿路村庄没有生成片段】 " + "Roadside village {} produced no pieces", village.placementId());
                    return false;
                }

                StructureStart start = new StructureStart(
                    structure,
                    chunkPos,
                    0,
                    new PiecesContainer(new ArrayList<>(pieces))
                );
                structureManager.setStartForStructure(sectionPos, structure, start, chunk);
                return true;
            }, item -> LOGGER.warn("【沿路村庄结构不可用】 " + "Roadside village structure {} is not available", item.structureId()),
            (item, error) -> LOGGER.error("【沿路村庄注入失败】 " + "Failed to inject roadside village {}", item.placementId(), error),
            items -> PendingRoadsideVillageStorage.consume(level, chunkPos, items), retries(level).villages, "roadside village", chunkPos);
    }

    /** 成功项逐条结算；缺注册项、空片段和临时异常保留待办，装饰失败不影响道路施工。 */
    static <T, S> void injectBatch(List<T> pending, Function<T, S> lookup, BiPredicate<T, S> inject,
                                  Consumer<T> missing, BiConsumer<T, Exception> failure,
                                  Consumer<List<T>> consume, RetryBudget<T> retries, String kind, ChunkPos chunkPos) {
        for (T item : pending) {
            if (!retries.available(item)) continue;
            try {
                S structure = lookup.apply(item);
                if (structure == null) {
                    missing.accept(item);
                    retries.failed(item);
                } else if (inject.test(item, structure)) {
                    // 写盘成功后才从内存清账；结算失败的条目下次仍可重试。
                    consume.accept(List.of(item));
                    retries.succeeded(item);
                } else {
                    retries.failed(item);
                }
            } catch (Exception e) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(e);
                retries.failed(item);
                failure.accept(item, e);
            }
            if (!retries.available(item)) {
                LOGGER.warn("【结构注入本轮重试已用尽，待办保留至下次开档】 kind={} chunk={} item={}",
                        kind, chunkPos, item);
            }
        }
    }
}
