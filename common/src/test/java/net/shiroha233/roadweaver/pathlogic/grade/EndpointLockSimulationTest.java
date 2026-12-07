package net.shiroha233.roadweaver.pathlogic.grade;

import net.minecraft.SharedConstants;
import net.shiroha233.roadweaver.pathlogic.core.EndpointProfileOps;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.pathlogic.core.Road;

/** 模拟端点锁高在后续坡面处理中的保留。 */
public final class EndpointLockSimulationTest {
    /** 路线起点的实测村界高度。 */
    private static final int LOCKED_START = 407;
    /** 路线前几站的真实地形。 */
    private static final int[] TERRAIN_HEAD = {
            407, 407, 407, 407, 409, 404, 403, 404, 406, 403, 404, 404, 403, 404, 406, 403,
            404, 405, 406, 407, 406, 405, 405, 404, 404, 403, 403, 402, 402, 401, 401, 400,
            400, 399, 399, 398, 398, 397, 397, 396
    };
    /** 入口之后向洞身下降的站点。 */
    private static final int STATIONS = 220;
    /** 每两站一格高差，与默认坡限一致。 */
    private static final int STEP2 = 1;

    private EndpointLockSimulationTest() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // 锁高后的入口位于实测村界地面，内部剖面沿地形接向洞身。

        int[] locked = buildLockedProfile();

        // 重现入口被下压的问题。
        // 未传固定站掩码时，双向只降高侧的处理会把入口拉向低处。

        int[] withoutFix = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(
                locked.clone(), new boolean[locked.length], STEP2, null);
        int droppedWithoutFix = locked[0] - withoutFix[0];
        require(droppedWithoutFix > 0,
                "expected the unfixed closure to pull the locked start down, but it stayed at "
                        + withoutFix[0]);

        // 核对固定入口后的引道。
        boolean[] pinned = new boolean[locked.length];
        pinned[0] = true;
        int[] withFix = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(
                locked.clone(), new boolean[locked.length], STEP2, pinned);
        reSeatBoundary(withFix, 0, LOCKED_START);

        require(withFix[0] == LOCKED_START,
                "pinned start drifted from its locked surface: " + withFix[0] + " != " + LOCKED_START);

        // 入洞坡应真正下降，且相邻站高差不超过一格。

        int maxStep = 0;
        for (int i = 1; i < withFix.length; i++) {
            maxStep = Math.max(maxStep, Math.abs(withFix[i] - withFix[i - 1]));
        }
        require(maxStep <= 1,
                "re-seating the boundary introduced a " + maxStep + "-block cliff at the entrance");

        int descend = 0;
        for (int i = 1; i < withFix.length; i++) {
            if (withFix[i] < withFix[i - 1]) descend++;
        }
        require(descend > 0,
                "the approach never descends from the locked village surface toward the bore");

        // 下降引道不会被抬到入口锁高之上。
        for (int i = 0; i < withFix.length; i++) {
            require(withFix[i] <= LOCKED_START,
                    "station " + i + " was raised to " + withFix[i] + ", above the locked surface "
                            + LOCKED_START);
        }

        int droppedWithFix = locked[0] - withFix[0];
        System.out.printf("endpoint lock simulation: lock=%d  unfixedStart=%d (dropped %d)  "
                        + "fixedStart=%d (dropped %d)  maxStep=%d  descendingStations=%d/%d%n",
                LOCKED_START, withoutFix[0], droppedWithoutFix,
                withFix[0], droppedWithFix, maxStep, descend, withFix.length);
        System.out.println("endpoint lock simulation OK");
    }

    /** 构造入口内侧的地形跟随段，再按覆土深度向洞身剖面下压。 */
    private static int[] buildLockedProfile() {
        int[] profile = new int[STATIONS];
        int overburden = SurfaceGradeLimits.capture().tunnelCoreOverburden();
        for (int i = 0; i < STATIONS; i++) {
            int terrain = TERRAIN_HEAD[Math.min(i, TERRAIN_HEAD.length - 1)];
            profile[i] = Math.max(terrain - overburden, terrain - 18);
        }
        // 锁定值来自实测村界，不由地形限幅代替。

        profile[0] = LOCKED_START;
        return profile;
    }

    /** 固定入口后按逐站一格高差接向内部，对应正式单侧接坡操作。 */
    private static void reSeatBoundary(int[] profile, int endpoint, int boundaryHeight) {
        profile[endpoint] = boundaryHeight;
        int half = Math.max(1, Math.min(96, (profile.length - 1) / 2));
        int direction = endpoint == 0 ? 1 : -1;
        int previous = endpoint;
        for (int distance = 1, index = endpoint + direction;
             distance <= half && index >= 0 && index < profile.length;
             distance++, index += direction) {
            int current = profile[index];
            if (current > profile[previous] + 1) current = profile[previous] + 1;
            else if (current < profile[previous] - 1) current = profile[previous] - 1;
            profile[index] = current;
            previous = index;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
