/* 文件职责：验证历史模式标签的解析和正式寻路器的创建行为。 */
package net.shiroha233.roadweaver.pathfinding;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import net.shiroha233.roadweaver.solverbridge.PathfinderFactory;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig.PathfindingAlgorithm;
import net.shiroha233.roadweaver.pipeline.ab.SolverMode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 模式标签用于离线对照。生产工厂在三种模式下均返回单个 {@link BandPathfinder}。 */
final class SolverModeWiringTest {

    private Object previous;

    @BeforeEach
    void remember() {
        previous = System.getProperty(SolverMode.PROPERTY);
        System.clearProperty(SolverMode.PROPERTY);
    }

    @AfterEach
    void restore() {
        if (previous == null) {
            System.clearProperty(SolverMode.PROPERTY);
        } else {
            System.setProperty(SolverMode.PROPERTY, previous.toString());
        }
    }

    @Test
    void noPropertyMeansBand() {
        assertEquals(SolverMode.CLASSIC, SolverMode.fromProperty(), "case=no-property-default");
        assertInstanceOf(BandPathfinder.class,
                PathfinderFactory.create(PathfindingAlgorithm.BAND),
                "默认模式应创建 BAND 寻路器");
    }

    @Test
    void propertyParsesEachMode() {
        System.setProperty(SolverMode.PROPERTY, "band");
        assertEquals(SolverMode.BAND, SolverMode.fromProperty(), "case=prop-band");
        System.setProperty(SolverMode.PROPERTY, "  AB  ");
        assertEquals(SolverMode.AB, SolverMode.fromProperty(), "case=prop-ab-trimmed");
        System.setProperty(SolverMode.PROPERTY, "nonsense");
        assertEquals(SolverMode.CLASSIC, SolverMode.fromProperty(), "case=prop-unknown-falls-back");
        System.setProperty(SolverMode.PROPERTY, "");
        assertEquals(SolverMode.CLASSIC, SolverMode.fromProperty(), "case=prop-empty-falls-back");
    }

    @Test
    void everyAlgorithmEnumYieldsBand() {
        for (PathfindingAlgorithm algo : PathfindingAlgorithm.values()) {
            Pathfinder byDecision = PathfinderFactory.decide(algo, SolverMode.CLASSIC);
            assertInstanceOf(BandPathfinder.class, byDecision,
                    "case=legacy-enum-maps-to-band-" + algo.name());
        }
    }

    @Test
    void bandModeTakesOverRegardlessOfAlgorithm() {
        assertInstanceOf(BandPathfinder.class,
                PathfinderFactory.decide(PathfindingAlgorithm.BAND, SolverMode.BAND),
                "case=band-overrides-algorithm");
        assertInstanceOf(BandPathfinder.class, PathfinderFactory.decide(null, SolverMode.BAND),
                "调用方省略算法时仍使用 BAND");
    }

    @Test
    void abModeUsesTheCurrentSingleSolver() {
        Pathfinder ab = PathfinderFactory.decide(PathfindingAlgorithm.BAND, SolverMode.AB);
        assertInstanceOf(BandPathfinder.class, ab, "AB 标签仍创建单个 BAND 寻路器");

        Pathfinder viaCreate;
        System.setProperty(SolverMode.PROPERTY, "ab");
        viaCreate = PathfinderFactory.create(PathfindingAlgorithm.BAND);
        assertInstanceOf(BandPathfinder.class, viaCreate, "case=ab-via-create");
    }

    @Test
    void abNeverClaimsToBeEffective() {
        assertTrue(SolverMode.AB.runsClassic(), "case=ab-runs-classic");
        assertTrue(SolverMode.AB.runsBand(), "case=ab-runs-band");
        assertEquals(SolverMode.CLASSIC, SolverMode.AB.effective(), "case=ab-effective-is-classic");
        assertEquals(SolverMode.BAND, SolverMode.BAND.effective(), "case=band-effective-is-band");
        assertEquals(SolverMode.CLASSIC, SolverMode.CLASSIC.effective(), "case=classic-effective-is-classic");
        assertInstanceOf(BandPathfinder.class,
                PathfinderFactory.createClassic(PathfindingAlgorithm.BAND),
                "case=classic-side-is-band");
    }
}
