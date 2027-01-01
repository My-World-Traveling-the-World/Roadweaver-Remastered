/* 文件职责：单路输入等待超时按可重试失败结案，避免提升为整批取消。 */
package net.shiroha233.roadweaver.util;

public final class RoadPlanningTimeoutException extends RoadInputUnavailableException {
    public RoadPlanningTimeoutException(String message) {
        super(message);
        RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
    }
}
