/* 文件职责：按路边村庄的预留位置选取模板，并确定朝向与占地。 */
package net.shiroha233.roadweaver.structures.precompute;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.block.JigsawBlock;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.util.RandomSource;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;

/** 按村庄种子打乱模板和拼接点，先尝试对准道路，再尝试让模板中心对齐锚点。 */
public final class RoadsideVillageJigsawPlanner {
    private RoadsideVillageJigsawPlanner() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/RoadsideVillageJigsawPlanner");

    public static List<PoolElementStructurePiece> createPieces(ServerLevel level,
                                                               PendingRoadsideVillage village,
                                                               StructureTemplateManager templateManager) {
        Registry<StructureTemplatePool> pools = level.registryAccess().registryOrThrow(Registries.TEMPLATE_POOL);
        RandomSource random = RandomSource.create(village.seed());
        List<PoolElementStructurePiece> pieces = new ArrayList<>();
        List<BoundingBox> occupied = new ArrayList<>();

        for (PendingRoadsideVillageSlot slot : village.slots()) {
            Optional<PoolElementStructurePiece> piece = createPieceForSlot(pools, templateManager, slot, village.style(), random, occupied);
            piece.ifPresent(value -> {
                pieces.add(value);
                occupied.add(value.getBoundingBox());
            });
        }

        LOGGER.debug("【沿路村庄拼接片段已创建】 " + "Created {} roadside village pieces for {}", pieces.size(), village.placementId());
        return pieces;
    }

    private static Optional<PoolElementStructurePiece> createPieceForSlot(Registry<StructureTemplatePool> pools,
                                                                         StructureTemplateManager templateManager,
                                                                         PendingRoadsideVillageSlot slot,
                                                                         ResourceLocation style,
                                                                         RandomSource random,
                                                                         List<BoundingBox> occupied) {
        ResourceLocation poolId = slot.poolId(style);
        ResourceKey<StructureTemplatePool> poolKey = ResourceKey.create(Registries.TEMPLATE_POOL, poolId);
        Optional<Holder.Reference<StructureTemplatePool>> holder = pools.getHolder(poolKey);
        if (holder.isEmpty() || holder.get().value().size() == 0) {
            LOGGER.debug("【沿路村庄模板池不可用】 " + "Roadside village pool {} is not available", poolId);
            return Optional.empty();
        }

        List<StructurePoolElement> candidates = holder.get().value().getShuffledTemplates(random);
        for (StructurePoolElement element : candidates) {
            Optional<BoundingBox> templateBounds = safeBoundingBox(templateManager, element, BlockPos.ZERO, Rotation.NONE);
            if (templateBounds.isEmpty() || shouldSkipElement(slot, templateBounds.get())) {
                continue;
            }

            Optional<PoolElementStructurePiece> piece = orientElement(templateManager, slot, element, random, occupied);
            if (piece.isPresent()) {
                return piece;
            }
        }

        return Optional.empty();
    }

    private static boolean isEmptyElementBounds(BoundingBox box) {
        return box.getXSpan() <= 1 && box.getZSpan() <= 1;
    }

    private static boolean shouldSkipElement(PendingRoadsideVillageSlot slot, BoundingBox box) {
        return slot.kind() != PendingRoadsideVillageSlot.SlotKind.VILLAGER && isEmptyElementBounds(box);
    }

    private static Optional<BoundingBox> safeBoundingBox(StructureTemplateManager templateManager,
                                                         StructurePoolElement element,
                                                         BlockPos position,
                                                         Rotation rotation) {
        try {
            return Optional.of(element.getBoundingBox(templateManager, position, rotation));
        } catch (IllegalStateException ex) {
            LOGGER.debug("【模板池元素不可放置，跳过该元素】 " + "Skipping non-placeable roadside village pool element: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private static List<StructureTemplate.StructureBlockInfo> safeJigsawBlocks(StructureTemplateManager templateManager,
                                                                               StructurePoolElement element,
                                                                               Rotation rotation,
                                                                               RandomSource random) {
        try {
            return element.getShuffledJigsawBlocks(templateManager, BlockPos.ZERO, rotation, random);
        } catch (IllegalStateException ex) {
            LOGGER.debug("【模板池元素没有拼接数据，跳过该元素】 " + "Skipping roadside village pool element without jigsaw data: {}", ex.getMessage());
            return List.of();
        }
    }

    private static Optional<PoolElementStructurePiece> orientElement(StructureTemplateManager templateManager,
                                                                    PendingRoadsideVillageSlot slot,
                                                                    StructurePoolElement element,
                                                                    RandomSource random,
                                                                    List<BoundingBox> occupied) {
        Rotation[] rotations = orderedRotations(rotationForOutward(slot.outward()));

        // 每个朝向只打乱一次拼接点。中心对齐放到最后，保持同种子后续模板的抽取顺序。
        for (Rotation rotation : rotations) {
            for (var jigsaw : safeJigsawBlocks(templateManager, element, rotation, random)) {
                if (JigsawBlock.getFrontFacing(jigsaw.state()) != slot.outward().getOpposite()) continue;
                var piece = tryPlace(templateManager, element, slot.anchor().subtract(jigsaw.pos()), rotation, occupied);
                if (piece.isPresent()) return piece;
            }
        }

        for (Rotation rotation : rotations) {
            Optional<BoundingBox> templateBounds = safeBoundingBox(templateManager, element, BlockPos.ZERO, rotation);
            if (templateBounds.isEmpty()) {
                continue;
            }

            BoundingBox zeroBox = templateBounds.get();
            BlockPos position = new BlockPos(
                slot.anchor().getX() - (zeroBox.minX() + zeroBox.maxX()) / 2,
                slot.anchor().getY() - zeroBox.minY(),
                slot.anchor().getZ() - (zeroBox.minZ() + zeroBox.maxZ()) / 2
            );
            var piece = tryPlace(templateManager, element, position, rotation, occupied);
            if (piece.isPresent()) return piece;
        }

        return Optional.empty();
    }

    private static Optional<PoolElementStructurePiece> tryPlace(StructureTemplateManager templateManager,
            StructurePoolElement element, BlockPos position, Rotation rotation, List<BoundingBox> occupied) {
        var bounds = safeBoundingBox(templateManager, element, position, rotation);
        if (bounds.isEmpty() || collides(bounds.get(), occupied)) return Optional.empty();
        return Optional.of(new PoolElementStructurePiece(templateManager, element, position,
                element.getGroundLevelDelta(), rotation, bounds.get(), JigsawStructure.DEFAULT_LIQUID_SETTINGS));
    }

    private static boolean collides(BoundingBox box, List<BoundingBox> occupied) {
        BoundingBox inflated = box.inflatedBy(1);
        for (BoundingBox other : occupied) {
            if (inflated.intersects(other)) {
                return true;
            }
        }
        return false;
    }

    private static Rotation rotationForOutward(Direction outward) {
        return switch (outward) {
            case NORTH -> Rotation.NONE;
            case EAST -> Rotation.CLOCKWISE_90;
            case SOUTH -> Rotation.CLOCKWISE_180;
            case WEST -> Rotation.COUNTERCLOCKWISE_90;
            default -> Rotation.NONE;
        };
    }

    private static Rotation[] orderedRotations(Rotation preferred) {
        return switch (preferred) {
            case NONE -> new Rotation[]{Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.COUNTERCLOCKWISE_90, Rotation.CLOCKWISE_180};
            case CLOCKWISE_90 -> new Rotation[]{Rotation.CLOCKWISE_90, Rotation.NONE, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90};
            case CLOCKWISE_180 -> new Rotation[]{Rotation.CLOCKWISE_180, Rotation.CLOCKWISE_90, Rotation.COUNTERCLOCKWISE_90, Rotation.NONE};
            case COUNTERCLOCKWISE_90 -> new Rotation[]{Rotation.COUNTERCLOCKWISE_90, Rotation.NONE, Rotation.CLOCKWISE_180, Rotation.CLOCKWISE_90};
        };
    }
}
