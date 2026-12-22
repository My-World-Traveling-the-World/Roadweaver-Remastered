/* 文件职责：标识可补齐的道路输入，避免查询未知被归为确定无路或永久施工缺口。 */
package net.shiroha233.roadweaver.util;

public class RoadInputUnavailableException extends RuntimeException {
    public RoadInputUnavailableException(String message) {
        super(message);
    }

    protected RoadInputUnavailableException(String message, Throwable cause, boolean suppression, boolean stack) {
        super(message, cause, suppression, stack);
    }
}
