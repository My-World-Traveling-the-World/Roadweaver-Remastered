package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UnknownEndpointApproachesTest {
    private final List<BlockPos> path = List.of(BlockPos.ZERO, new BlockPos(1, 0, 0));

    @Test
    void selectsTheActualCachedPathEndRegardlessOfConnectionDirection() {
        var centers = java.util.stream.IntStream.rangeClosed(0, 32)
                .mapToObj(x -> new BlockPos(x, 0, 0)).toList();
        var first = new UnknownEndpointApproaches();
        var reversed = new UnknownEndpointApproaches();
        first.add(centers, centers.getFirst(), BlockPos::getX);
        reversed.add(centers.reversed(), centers.getFirst(), BlockPos::getX);
        assertArrayEquals(first.sharedProfile(), reversed.sharedProfile());
        assertEquals(0, reversed.sharedProfile()[0]);
    }

    @Test
    void failedDirectionDoesNotPinHealthyApproachesToZero() {
        var approaches = new UnknownEndpointApproaches();
        approaches.add(path, false, p -> {
            if (p.getX() == 1) throw new IllegalStateException("采样失败");
            return -60;
        });
        assertNull(approaches.sharedProfile(), "失败前的局部高度也不能参与协商");
        approaches.add(path, false, p -> 70);
        assertArrayEquals(new int[]{70, 70}, approaches.sharedProfile());
        assertEquals(70, approaches.lowest());
    }

    @Test
    void actualZeroHeightRemainsValidAndTailIsReadInReverse() {
        var approaches = new UnknownEndpointApproaches();
        approaches.add(path, true, p -> p.getX());
        assertArrayEquals(new int[]{1, 0}, approaches.sharedProfile());
        assertEquals(0, approaches.lowest());
    }

    @Test
    void cancellationAndFatalErrorsPropagate() {
        var approaches = new UnknownEndpointApproaches();
        assertThrows(CancellationException.class, () -> approaches.add(path, false,
                p -> { throw new CancellationException(); }));
        assertThrows(AssertionError.class, () -> approaches.add(path, false,
                p -> { throw new AssertionError(); }));
    }
}
