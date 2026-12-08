/* 文件职责：从并排改线的正式重建入口验证取消与致命异常传播，普通世界读取失败仍可保留原路。 */
package net.shiroha233.roadweaver.generation;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class GenerationFailurePropagationTest {
    private static final StructureConnection CONNECTION = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(32));

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void reroutePropagatesCancellationAndWrappedFatalErrors(int kind) throws Exception {
        Throwable cause = kind == 2 ? new AssertionError("模拟不可恢复的世界读取失败") : new CancellationException("模拟改线取消");
        RuntimeException failure = kind == 0 ? (CancellationException) cause : new CompletionException(cause);
        var level = level(failure);
        assertSame(cause, assertThrows(cause.getClass(), () -> RoadGenerationService.regenerateRoadWithoutPersist(level, CONNECTION)));
    }

    @Test
    void ordinaryWorldReadFailureStillAllowsTheCallerToKeepItsOriginalRoad() throws Exception {
        assertNull(RoadGenerationService.regenerateRoadWithoutPersist(
                level(new IllegalStateException("模拟本次世界读取失败")), CONNECTION));
    }

    private static FailingLevel level(RuntimeException failure) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var level = (FailingLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(FailingLevel.class);
        level.failure = failure;
        return level;
    }

    /** 只让实际生成入口的首次注册表读取失败，不启动服务器或构造真实世界。 */
    private static final class FailingLevel extends ServerLevel {
        private RuntimeException failure;

        private FailingLevel() {
            super(null, null, null, null, null, null, null, false, 0, List.of(), false, null);
        }

        @Override
        public RegistryAccess registryAccess() {
            throw failure;
        }
    }
}
