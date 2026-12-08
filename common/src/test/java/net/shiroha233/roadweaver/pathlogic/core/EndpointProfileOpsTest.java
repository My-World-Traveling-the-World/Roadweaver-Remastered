/* 文件职责：验证端点锁高、共享接近剖面和最终坡度闭合。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证实测入口与未知端点协商高度的锁定、共享剖面和末次接坡。 */
class EndpointProfileOpsTest {
    @Test
    void finalBoundarySeatingRespectsBothPinnedEndsAndTwoStationGrade() {
        int[] profile = {70, 71, 72, 72, 72, 71, 70};
        boolean[] pins = {true, false, false, false, false, false, true};
        EndpointProfileOps.closePinnedGrades(profile, pins, null, 1, null);
        assertEquals(70, profile[0]);
        assertEquals(70, profile[6]);
        for (int i = 2; i < profile.length; i++) assertTrue(Math.abs(profile[i] - profile[i - 2]) <= 1);
        for (int i = 1; i < profile.length; i++) assertTrue(Math.abs(profile[i] - profile[i - 1]) <= 1);
    }

    @Test
    void finalBoundarySeatingKeepsInteriorPinsAndUsesActualSpacing() {
        int[] profile = {64, 66, 68, 70, 72};
        int[] expected = profile.clone();
        EndpointProfileOps.closePinnedGrades(profile, new boolean[]{true, false, true, false, true},
                null, 2, new double[]{1, 2, 2, 2, 2});
        assertArrayEquals(expected, profile);
    }

    @Test
    void slopingBridgeDoesNotPreventTheDistantEndpointRampFromClosing() {
        int[] profile = {60, 60, 60, 60, 60, 61, 62, 70, 70, 70, 70, 70, 70, 70, 66};
        boolean[] crossing = new boolean[profile.length];
        Arrays.fill(crossing, 4, 7, true);
        boolean[] pins = crossing.clone();
        pins[0] = pins[profile.length - 1] = true;
        EndpointProfileOps.closePinnedGrades(profile, pins, crossing, 1, null);
        assertEquals(60, profile[4]);
        assertEquals(61, profile[5]);
        assertEquals(62, profile[6]);
        assertEquals(66, profile[14]);
        assertTrue(Math.abs(profile[14] - profile[13]) <= 1);
        assertTrue(Math.abs(profile[14] - profile[12]) <= 1);
    }

    private static int[] filled(int n, int y) {
        int[] a = new int[n];
        Arrays.fill(a, y);
        return a;
    }

    // 共享接近剖面。

    @Test
    void 共享剖面从起点向外逐站复制() {
        int[] profile = filled(8, 64);
        int[] shared = {70, 69, 68, 67};

        EndpointProfileOps.applySharedApproachProfile(profile, 0, shared);

        assertArrayEquals(new int[]{70, 69, 68, 67, 64, 64, 64, 64}, profile,
                "endpoint=0 时方向朝 +x，共享剖面必须逐站照抄，内侧不受影响");
    }

    @Test
    void 共享剖面从终点向内逐站复制() {
        int[] profile = filled(8, 64);
        int[] shared = {70, 69, 68};

        EndpointProfileOps.applySharedApproachProfile(profile, 7, shared);

        assertArrayEquals(new int[]{64, 64, 64, 64, 64, 68, 69, 70}, profile,
                "endpoint=n−1 时方向朝 −x：第 n−1 站拿 shared[0]，向内依次取");
    }

    @Test
    void 共享剖面比路线长时被截断而不是越界() {
        int[] profile = filled(5, 64);
        int[] shared = {70, 69, 68, 67, 66, 65, 64, 63};

        EndpointProfileOps.applySharedApproachProfile(profile, 0, shared);

        assertArrayEquals(new int[]{70, 69, 68, 67, 66}, profile,
                "共享剖面 8 站、路线 5 站 ⇒ 只铺 5 站，剩下的丢弃，不许抛异常");
    }

    @Test
    void 共享剖面的空输入与非端点都是空操作() {
        int[] profile = filled(6, 64);
        int[] snapshot = profile.clone();

        EndpointProfileOps.applySharedApproachProfile(profile, 0, null);
        EndpointProfileOps.applySharedApproachProfile(profile, 0, new int[0]);
        EndpointProfileOps.applySharedApproachProfile(profile, -1, new int[]{70});
        EndpointProfileOps.applySharedApproachProfile(profile, 6, new int[]{70});
        EndpointProfileOps.applySharedApproachProfile(null, 0, new int[]{70});

        assertArrayEquals(snapshot, profile, "null / 空共享剖面 / 端点越界都必须是空操作");
    }

    // 单侧入口接坡。

    @Test
    void 已知地表端点被精确钉住() {
        int[] profile = filled(21, 60);

        EndpointProfileOps.applySingleBoundaryGrade(profile, 0, 73);

        assertEquals(73, profile[0], "端点必须精确等于实测地表，差一格就是玩家能看出来的错位");
    }

    @Test
    void 已知地表端点的引道每站最多动一格() {
        int[] profile = filled(21, 60);

        EndpointProfileOps.applySingleBoundaryGrade(profile, 0, 73);

        // 引道窗口 = max(1, min(96, (21-1)/2)) = 10 站
        for (int i = 1; i <= 10; i++) {
            int delta = Math.abs(profile[i] - profile[i - 1]);
            assertTrue(delta <= 1,
                    "引道第 " + i + " 站与前站相差 " + delta + " 格，超过 ±1 上限："
                            + Arrays.toString(profile));
        }
        assertTrue(profile[10] < 73, "引道必须向内降下来，不能一路平推 73");
    }

    @Test
    void 单边界操作对越界端点与null是空操作() {
        int[] profile = filled(10, 64);
        int[] snapshot = profile.clone();

        EndpointProfileOps.applySingleBoundaryGrade(profile, -1, 70);
        EndpointProfileOps.applySingleBoundaryGrade(profile, 10, 70);
        EndpointProfileOps.applySingleBoundaryGrade(null, 0, 70);

        assertArrayEquals(snapshot, profile, "越界端点与 null 剖面都必须是空操作");
    }

    // ── applyPreferCutBoundaryGrade（核心契约：只降不升）─────────────────

    @Test
    void 偏好挖方的边界锁定绝不抬高低于坡线的站() {
        // 端点要钉在 100，但邻居都在 5 —— 这是「结构在高处、山谷在下面」的极端情形。
        int[] profile = {5, 5, 5, 5, 5};
        profile[0] = 5;

        EndpointProfileOps.applyPreferCutBoundaryGrade(profile, 0, 5);
        assertArrayEquals(new int[]{5, 5, 5, 5, 5}, profile,
                "端点是 5、邻居也是 5 ⇒ 什么都不该变");

        int[] steep = {0, 0, 0, 0, 0};
        EndpointProfileOps.applyPreferCutBoundaryGrade(steep, 0, 100);
        assertArrayEquals(new int[]{100, 0, 0, 0, 0}, steep,
                "★ 只降不升：邻居低于坡线时必须保持 0，绝不能被动抬高去迁就端点");
    }

    @Test
    void 偏好挖方把高处一站一格压到锁定高度() {
        int[] profile = {0, 100, 100, 100, 100};

        EndpointProfileOps.applyPreferCutBoundaryGrade(profile, 0, 50);

        assertArrayEquals(new int[]{50, 51, 52, 53, 54}, profile,
                "高于坡线（前站+1）的站必须一站一格压下来，最终与锁定高度平滑衔接");
    }

    @Test
    void 偏好挖方从终点方向工作且对越界安全() {
        int[] profile = {100, 100, 100, 0};
        EndpointProfileOps.applyPreferCutBoundaryGrade(profile, 3, 50);
        // 从终点向内：index2 先被压到 50+1=51，index1 到 52，index0 到 53
        assertArrayEquals(new int[]{53, 52, 51, 50}, profile,
                "endpoint=n−1 时方向朝 −x，同样一站一格压下来（越靠内被压得越少）");

        int[] untouched = {1, 1, 1, 1};
        EndpointProfileOps.applyPreferCutBoundaryGrade(untouched, 4, 9);
        assertArrayEquals(new int[]{1, 1, 1, 1}, untouched, "端点越界必须是空操作");
    }
}
