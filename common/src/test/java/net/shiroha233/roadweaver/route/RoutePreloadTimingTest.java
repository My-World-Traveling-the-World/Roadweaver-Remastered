/* 文件职责：穷举真实施工进度的结算状态，防止失败连接导致预加载无限等待。 */
package net.shiroha233.roadweaver.route;

/** 生产预加载直接读取Snapshot.isSettled，本自测使用同一入口。 */
public final class RoutePreloadTimingTest {
    private RoutePreloadTimingTest() {}

    public static void main(String[] args) {
        require(!RouteBuildProgress.Snapshot.EMPTY.isSettled(), "未提交路线不能预加载");
        for (int total = 1; total <= 16; total++) {
            for (int failed = 0; failed <= total; failed++) {
                var settled = new RouteBuildProgress.Snapshot(total, 0, 0, total - failed, failed, 0);
                require(settled.isSettled(), "失败连接结算后仍须预加载已完成路段");
                for (int active = 1; active <= total; active++) {
                    int remaining = total - active;
                    var planned = new RouteBuildProgress.Snapshot(total, active, 0, remaining, 0, 0);
                    var generating = new RouteBuildProgress.Snapshot(total, 0, active, remaining, 0, 0);
                    require(!planned.isSettled(), "排队连接尚未结算");
                    require(!generating.isSettled(), "生成中的连接尚未结算");
                }
            }
        }
        System.out.println("RoutePreloadTimingTest: PASS");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
