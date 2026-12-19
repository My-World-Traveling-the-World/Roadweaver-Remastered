package net.shiroha233.roadweaver.pathfinding.sampling;

/** 跨包行为回归使用正式缓存与认领流程，只替换实际地形后端。 */
public final class AccurateSamplerFixture {
    private AccurateSamplerFixture() {}

    public static AccurateHeightSampler create(AccurateHeightBackend backend) {
        return new AccurateHeightSampler(null, backend, AccurateSampleStore.noop());
    }
}
