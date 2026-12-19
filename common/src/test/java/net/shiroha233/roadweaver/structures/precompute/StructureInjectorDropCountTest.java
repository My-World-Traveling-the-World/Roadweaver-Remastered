package net.shiroha233.roadweaver.structures.precompute;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 真实注入分支共用的逐项结算和有限重试回归。 */
class StructureInjectorDropCountTest {
    private static final ChunkPos CHUNK = new ChunkPos(9, -11);

    @Test void emptyBatchDoesNotReadOrConsume() {
        StructureInjector.injectBatch(List.<String>of(), item -> fail("不能查注册表"),
                (item, value) -> fail("不能写结构"), item -> fail("不能丢弃"), (item, error) -> fail(error),
                items -> fail("不能结算空批"), new StructureInjector.RetryBudget<>(), "structure", CHUNK);
    }

    @Test void onlySuccessfulEntriesAreConsumedAndFailedEntriesRetry() {
        var registry = Map.of("present", 1, "rejected", 2, "broken", 3);
        var pending = new ArrayList<>(List.of("unknown", "present", "rejected", "broken"));
        var failures = new ArrayList<String>();
        var retries = new StructureInjector.RetryBudget<String>();
        StructureInjector.injectBatch(List.copyOf(pending), registry::get, (item, value) -> {
            if (value == 3) throw new IllegalArgumentException("模拟临时失败");
            return value == 1;
        }, item -> {}, (item, error) -> failures.add(item), pending::removeAll, retries, "structure", CHUNK);
        assertEquals(List.of("unknown", "rejected", "broken"), pending);
        assertEquals(List.of("broken"), failures);
        StructureInjector.injectBatch(List.copyOf(pending), item -> 1, (item, value) -> true,
                item -> fail(), (item, error) -> fail(error), pending::removeAll, retries, "structure", CHUNK);
        assertTrue(pending.isEmpty());
    }

    @Test void permanentlyBrokenDecorationHasThreeAttemptsAndKeepsItsPendingEntry() {
        var pending = new ArrayList<>(List.of("broken"));
        var attempts = new AtomicInteger();
        var retries = new StructureInjector.RetryBudget<String>();
        for (int i = 0; i < 10; i++) StructureInjector.injectBatch(List.copyOf(pending), item -> 1,
                (item, value) -> { attempts.incrementAndGet(); return false; }, item -> fail(),
                (item, error) -> fail(error), pending::removeAll, retries, "village", CHUNK);
        assertEquals(3, attempts.get());
        assertEquals(List.of("broken"), pending);
        assertTrue(new StructureInjector.RetryBudget<String>().available("broken"), "重开世界重置本轮重试额度");
    }

    @Test void settlementFailureKeepsTheEntryAndDoesNotStopTheNextDecoration() {
        var pending = new ArrayList<>(List.of("retry", "ready"));
        var errors = new ArrayList<String>();
        var retries = new StructureInjector.RetryBudget<String>();
        StructureInjector.injectBatch(List.copyOf(pending), item -> 1, (item, value) -> true,
                item -> fail(), (item, error) -> errors.add(item), items -> {
                    if (items.contains("retry")) throw new java.io.UncheckedIOException(new java.io.IOException("占用"));
                    pending.removeAll(items);
                }, retries, "structure", CHUNK);
        assertEquals(List.of("retry"), pending);
        assertEquals(List.of("retry"), errors);
        StructureInjector.injectBatch(List.copyOf(pending), item -> 1, (item, value) -> true,
                item -> fail(), (item, error) -> fail(error), pending::removeAll, retries, "structure", CHUNK);
        assertTrue(pending.isEmpty());
    }
}
