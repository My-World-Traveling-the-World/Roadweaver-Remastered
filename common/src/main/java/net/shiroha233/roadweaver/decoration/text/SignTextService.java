/* 文件职责：路牌文本服务。 */
package net.shiroha233.roadweaver.decoration.text;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.shiroha233.roadweaver.persistence.files.SignTextFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.SignTextShardStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 路牌文本服务
 */
public final class SignTextService {
    private SignTextService() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private static final int CHUNK_BUDGET_PER_TICK = 8;
    private static final int WRITE_BUDGET_PER_CHUNK = 32;
    private static final int MAX_DISTANCE_TEXT_LEN = 32;
    private static final int MAX_MEMORY_RETRIES = 2;

    private static final ConcurrentLinkedQueue<Long> DIRTY_CHUNKS = new ConcurrentLinkedQueue<>();
    private static final ConcurrentHashMap<Long, Boolean> DIRTY_MARKS = new ConcurrentHashMap<>();

    public static void tick(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;

        if (DIRTY_CHUNKS.isEmpty()) return;

        int budget = CHUNK_BUDGET_PER_TICK;
        while (budget-- > 0) {
            Long chunkKey = DIRTY_CHUNKS.poll();
            if (chunkKey == null) return;
            DIRTY_MARKS.remove(chunkKey);

            int chunkX = ChunkPos.getX(chunkKey);
            int chunkZ = ChunkPos.getZ(chunkKey);
            try {
                processChunk(level, chunkX, chunkZ);
            } catch (java.io.UncheckedIOException unavailable) {
                // 脏标记仍属于原区块，下一次调度继续；本 tick 不反复打开被锁的文件。
                markChunkDirty(level, chunkX, chunkZ);
                LOGGER.debug("路牌分片暂不可用，保留待写项：{},{}", chunkX, chunkZ, unavailable);
                return;
            }
        }
    }

    public static void clearPending() {
        DIRTY_CHUNKS.clear();
        DIRTY_MARKS.clear();
        SignTextShardStorage.clearAllMemory();
    }

    public static void onChunkReady(ServerLevel level, ChunkPos chunkPos) {
        if (level == null || chunkPos == null || !Level.OVERWORLD.equals(level.dimension())) return;
        markChunkDirty(level, chunkPos.x, chunkPos.z);
    }

    public static void onDimensionUnload(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        DIRTY_CHUNKS.clear();
        DIRTY_MARKS.clear();
        SignTextShardStorage.clearLevel(level);
    }

    /** 仅认完整的双面模板。刚立起的空牌还须有同一坐标的待写任务。 */
    public static boolean isRoadSign(ServerLevel level, HangingSignBlockEntity sign) {
        var front = sign.getText(true);
        var back = sign.getText(false);
        if (sign.isWaxed() || !blank(front, 2, 4)) return false;
        if (front.getMessage(0, false).equals(Component.translatable("gui.roadweaver.sign.next_location"))) {
            return front.getMessage(1, false).getString().matches("[0-9]+ m")
                    && back.getMessage(0, false).equals(Component.literal("----------"))
                    && back.getMessage(1, false).equals(Component.translatable("gui.roadweaver.sign.welcome"))
                    && back.getMessage(2, false).equals(Component.translatable("gui.roadweaver.sign.traveller"))
                    && back.getMessage(3, false).equals(Component.literal("----------"));
        }
        if (!blank(back, 0, 4)) return false;
        if (blank(front, 0, 2)) return SignTextShardStorage.hasMemoryPending(level, sign.getBlockPos());
        return front.getMessage(0, false).equals(Component.translatable("gui.roadweaver.sign.sea_question.line1"))
                && front.getMessage(1, false).equals(Component.translatable("gui.roadweaver.sign.sea_question.line2"));
    }

    private static boolean blank(SignText text, int start, int end) {
        for (int line = start; line < end; line++) {
            if (!text.getMessage(line, false).getString().isEmpty()) return false;
        }
        return true;
    }

    public static void writeDistanceSign(WorldGenLevel level, BlockPos pos, String text) {
        net.minecraft.world.level.Level l = level.getLevel();
        if (!(l instanceof net.minecraft.server.level.ServerLevel sLevel) || !Level.OVERWORLD.equals(sLevel.dimension())) return;

        try {
            String safeText = sanitizeDistanceText(text);
            SignTextShardStorage.upsert(sLevel, pos, SignTextShardStorage.TYPE_DISTANCE, safeText);
            markChunkDirty(sLevel, pos.getX() >> 4, pos.getZ() >> 4);
        } catch (Throwable t) {
            LOGGER.warn("【距离路牌文字任务入队失败】 " + "Queue distance sign text failed at {}", pos, t);
        }
    }

    private static boolean tryWriteDistanceSign(ServerLevel sLevel, BlockPos pos, String text) {
        LevelChunk chunk = sLevel.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return false;
        BlockEntity be = chunk.getBlockEntity(pos);
        if (!(be instanceof HangingSignBlockEntity sign)) return false;

        SignText front = sign.getText(true);
        front = front.setMessage(0, Component.translatable("gui.roadweaver.sign.next_location"));
        front = front.setMessage(1, Component.literal(text + " m"));
        front = front.setMessage(2, Component.literal(""));
        front = front.setMessage(3, Component.literal(""));
        sign.setText(front, true);

        SignText back = sign.getText(false);
        back = back.setMessage(0, Component.literal("----------"));
        back = back.setMessage(1, Component.translatable("gui.roadweaver.sign.welcome"));
        back = back.setMessage(2, Component.translatable("gui.roadweaver.sign.traveller"));
        back = back.setMessage(3, Component.literal("----------"));
        sign.setText(back, false);

        sign.setChanged();
        return true;
    }

    public static void writeSeaQuestionSign(WorldGenLevel level, BlockPos pos) {
        net.minecraft.world.level.Level l = level.getLevel();
        if (!(l instanceof net.minecraft.server.level.ServerLevel sLevel) || !Level.OVERWORLD.equals(sLevel.dimension())) return;

        try {
            SignTextShardStorage.upsert(sLevel, pos, SignTextShardStorage.TYPE_SEA_QUESTION, "");
            markChunkDirty(sLevel, pos.getX() >> 4, pos.getZ() >> 4);
        } catch (Throwable t) {
            LOGGER.warn("【海洋问号路牌文字任务入队失败】 " + "Queue sea-question sign text failed at {}", pos, t);
        }
    }

    private static boolean tryWriteSeaQuestionSign(ServerLevel sLevel, BlockPos pos) {
        LevelChunk chunk = sLevel.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return false;
        BlockEntity be = chunk.getBlockEntity(pos);
        if (!(be instanceof HangingSignBlockEntity sign)) return false;

        SignText front = sign.getText(true);
        front = front.setMessage(0, Component.translatable("gui.roadweaver.sign.sea_question.line1"));
        front = front.setMessage(1, Component.translatable("gui.roadweaver.sign.sea_question.line2"));
        front = front.setMessage(2, Component.literal(""));
        front = front.setMessage(3, Component.literal(""));
        sign.setText(front, true);

        SignText back = sign.getText(false);
        back = back.setMessage(0, Component.literal(""));
        back = back.setMessage(1, Component.literal(""));
        back = back.setMessage(2, Component.literal(""));
        back = back.setMessage(3, Component.literal(""));
        sign.setText(back, false);

        sign.setChanged();
        return true;
    }

    private static void processChunk(ServerLevel level, int chunkX, int chunkZ) {
        if (!Level.OVERWORLD.equals(level.dimension())) return;
        if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) return;
        boolean needRetry = false;

        List<SignTextShardStorage.PendingSignWrite> memoryPending =
                SignTextShardStorage.takeMemoryByChunk(level, chunkX, chunkZ, WRITE_BUDGET_PER_CHUNK);
        var spill = new ArrayList<SignTextShardStorage.PendingSignWrite>();
        for (SignTextShardStorage.PendingSignWrite row : memoryPending) {
            if (row == null || row.pos() == null) continue;
            boolean ok = tryWrite(level, row.pos(), row.signType(), row.payload());
            if (!ok && !shouldDrop(level, row.pos())) {
                if (row.retryCount() >= MAX_MEMORY_RETRIES) {
                    spill.add(row);
                } else {
                    SignTextShardStorage.requeue(level, row);
                }
                needRetry = true;
            }
        }

        if (!spill.isEmpty()) {
            try {
                SignTextShardStorage.upsertBatch(level, spill);
            } catch (java.io.UncheckedIOException unavailable) {
                // 文件写入才移交所有权；未成功的整批放回，避免丢字。
                for (var row : spill) SignTextShardStorage.requeue(level, row);
                throw unavailable;
            }
        }
        int remainingBudget = Math.max(0, WRITE_BUDGET_PER_CHUNK - memoryPending.size());
        if (remainingBudget == 0) {
            // 本轮没有机会查磁盘；即使内存刚好处理完，仍须回来消费旧分片。
            markChunkDirty(level, chunkX, chunkZ);
            return;
        }

        List<SignTextFileStorage.PendingSignText> pending = SignTextFileStorage.queryByChunk(level, chunkX, chunkZ, remainingBudget);
        if (pending.isEmpty()) {
            if (needRetry || SignTextShardStorage.hasMemoryPending(level, chunkX, chunkZ)) {
                markChunkDirty(level, chunkX, chunkZ);
            }
            return;
        }

        ArrayList<Long> doneIds = new ArrayList<>(pending.size());

        for (SignTextFileStorage.PendingSignText row : pending) {
            boolean ok = tryWrite(level, row.pos(), row.signType(), row.payload());

            if (ok || shouldDrop(level, row.pos())) {
                doneIds.add(row.id());
            } else {
                needRetry = true;
            }
        }

        if (!doneIds.isEmpty()) {
            SignTextFileStorage.deleteByIds(level, doneIds);
        }
        if (pending.size() == remainingBudget || needRetry || SignTextShardStorage.hasMemoryPending(level, chunkX, chunkZ)) {
            markChunkDirty(level, chunkX, chunkZ);
        }
    }

    private static void markChunkDirty(ServerLevel level, int chunkX, int chunkZ) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        long key = ChunkPos.asLong(chunkX, chunkZ);
        if (DIRTY_MARKS.putIfAbsent(key, Boolean.TRUE) != null) return;
        DIRTY_CHUNKS.add(key);
    }

    private static boolean shouldDrop(ServerLevel level, BlockPos pos) {
        return !level.getBlockState(pos).is(BlockTags.ALL_HANGING_SIGNS);
    }

    public static void flushPersistentFallback(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        SignTextShardStorage.flushPending(level);
    }

    private static String sanitizeDistanceText(String text) {
        if (text == null || text.isEmpty()) return "0";
        if (text.length() <= MAX_DISTANCE_TEXT_LEN) return text;
        return text.substring(0, MAX_DISTANCE_TEXT_LEN);
    }

    private static boolean tryWrite(ServerLevel level, BlockPos pos, int signType, String payload) {
        return switch (signType) {
            case SignTextShardStorage.TYPE_DISTANCE -> tryWriteDistanceSign(level, pos, payload);
            case SignTextShardStorage.TYPE_SEA_QUESTION -> tryWriteSeaQuestionSign(level, pos);
            default -> true;
        };
    }
}
