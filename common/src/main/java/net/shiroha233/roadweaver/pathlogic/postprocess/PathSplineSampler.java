/* 文件职责：把控制点采成水平样条，并按原始站序投影目标高度；保持桥头和急弯的参数化规则。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.Vec2d;
import java.util.*;

import net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.CurveMode;

import static net.shiroha233.roadweaver.pathlogic.postprocess.PathControlRelaxer.SHARP_TURN_FREEZE_DEG;
import static net.shiroha233.roadweaver.pathlogic.postprocess.PathControlRelaxer.turningAngleDeg;

// 只接收几何与掩码，避免采样数学再反向依赖持有世界对象的后处理门面。
final class PathSplineSampler {
    private PathSplineSampler() { }

    /** 第 {@code i} 条腿（控制点 i → i+1）是否属于桥面（任一端点在桥上）。 */
    static boolean bridgeTouching(boolean[] bridgeMask, int i) {
        if (bridgeMask == null || i < 0 || i >= bridgeMask.length - 1) return false;
        return bridgeMask[i] || bridgeMask[i + 1];
    }

    static List<Vec2d> generateSplinePoints(List<BlockPos> controlPoints,
                                                     boolean[] bridgeMask, CurveMode curveMode) {
        // 急弯顶点两侧沿折线采样，防止样条切线把路面推到发卡弯外。
        int nCtrl = controlPoints.size();
        boolean[] sharpAt = new boolean[nCtrl];
        for (int k = 1; k < nCtrl - 1; k++) {
            BlockPos ca = controlPoints.get(k - 1), cb = controlPoints.get(k), cc = controlPoints.get(k + 1);
            sharpAt[k] = turningAngleDeg(ca.getX(), ca.getZ(), cb.getX(), cb.getZ(), cc.getX(), cc.getZ())
                    >= SHARP_TURN_FREEZE_DEG;
        }

        List<Vec2d> splinePoints = new ArrayList<>();
        for (int i = 0; i < controlPoints.size() - 1; i++) {
            // 首尾重复端点，省去复制整条控制线。
            BlockPos p0 = controlPoints.get(Math.max(0, i - 1));
            BlockPos p1 = controlPoints.get(i);
            BlockPos p2 = controlPoints.get(i + 1);
            BlockPos p3 = controlPoints.get(Math.min(nCtrl - 1, i + 2));
            double dist = Math.sqrt(p1.distSqr(p2));
            int steps = Math.max(1, (int) Math.ceil(dist * 4.0));
            boolean bridgeSeg = bridgeTouching(bridgeMask, i);
            // 桥段和两端各一段沿原线采样，避免样条改变桥头接入方向。
            boolean nearBridge = bridgeSeg
                    || bridgeTouching(bridgeMask, i - 1)
                    || bridgeTouching(bridgeMask, i + 1);
            boolean sharpSeg = sharpAt[i] || sharpAt[i + 1];

            for (int s = 0; s < steps; s++) {
                double t = (double) s / steps;
                Vec2d pt;
                if (nearBridge || sharpSeg || curveMode == CurveMode.LINEAR) {
                    pt = SplineHelper.lerp2d(p1.getX(), p1.getZ(), p2.getX(), p2.getZ(), t);
                } else if (curveMode == CurveMode.BEZIER_CASTELJAU) {
                    pt = SplineHelper.catmullRomBezierCasteljau(p0.getX(), p0.getZ(), p1.getX(), p1.getZ(),
                            p2.getX(), p2.getZ(), p3.getX(), p3.getZ(), t);
                } else {
                    pt = SplineHelper.catmullRomSpline(p0.getX(), p0.getZ(), p1.getX(), p1.getZ(),
                            p2.getX(), p2.getZ(), p3.getX(), p3.getZ(), t);
                }
                splinePoints.add(pt);
            }
        }
        BlockPos last = controlPoints.get(controlPoints.size() - 1);
        splinePoints.add(new Vec2d(last.getX(), last.getZ()));
        return splinePoints;
    }

    static List<BlockPos> extractCenters(List<Vec2d> splinePoints,
                                                  List<BlockPos> rawPath, int[] rawTargetY,
                                                  List<Double> outCenterDists) {
        List<BlockPos> centers = new ArrayList<>();
        double currentDist = 0;
        double nextCenterDist = 0;
        int rawSegmentHint = 0;

        for (int i = 0; i < splinePoints.size(); i++) {
            Vec2d p = splinePoints.get(i);
            if (i > 0) currentDist += p.dist(splinePoints.get(i - 1));

            if (currentDist + 0.5 >= nextCenterDist || i == splinePoints.size() - 1) {
                int cx = (int) Math.round(p.x());
                int cz = (int) Math.round(p.z());
                HeightProjection projection = interpolateYNearPathOrder(
                        cx, cz, rawPath, rawTargetY, rawSegmentHint);
                int y = projection.y();
                rawSegmentHint = projection.segmentIndex();
                BlockPos centerPos = new BlockPos(cx, y, cz);
                if (centers.isEmpty() || !centers.get(centers.size() - 1).equals(centerPos)) {
                    centers.add(centerPos);
                    outCenterDists.add(currentDist);
                    nextCenterDist = currentDist + 1.0;
                }
            }
        }
        return centers;
    }

    static HeightProjection interpolateYNearPathOrder(int cx,
                                                               int cz,
                                                               List<BlockPos> rawPath,
                                                               int[] rawTargetY,
                                                               int hint) {
        double bestDistSq = Double.MAX_VALUE;
        double bestT = 0;
        int bestSeg = Math.max(0, Math.min(rawPath.size() - 2, hint));
        // 只向前搜索原32段窗口；立交第二次经过同一X/Z时不能投回已走过的低处道路。
        int searchStart = bestSeg;
        int searchEnd = Math.min(rawPath.size() - 2, bestSeg + 32);

        for (int i = searchStart; i <= searchEnd; i++) {
            BlockPos a = rawPath.get(i);
            BlockPos b = rawPath.get(i + 1);
            double ax = a.getX(), az = a.getZ();
            double dx = b.getX() - ax, dz = b.getZ() - az;
            double lenSq = dx * dx + dz * dz;
            double t = (lenSq < 1e-9) ? 0.0
                    : Math.max(0.0, Math.min(1.0, ((cx - ax) * dx + (cz - az) * dz) / lenSq));
            double projX = ax + t * dx, projZ = az + t * dz;
            double dSq = (cx - projX) * (cx - projX) + (cz - projZ) * (cz - projZ);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestT = t;
                bestSeg = i;
            }
        }
        int y0 = rawTargetY[bestSeg];
        int y1 = rawTargetY[Math.min(bestSeg + 1, rawTargetY.length - 1)];
        return new HeightProjection(
                (int) Math.round(y0 + (y1 - y0) * bestT), bestSeg);
    }

    private record HeightProjection(int y, int segmentIndex) {
    }

}
