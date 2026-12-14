/* 文件职责：按注册顺序向关联模组同步分发开局生成和河流预热通知。 */
package net.shiroha233.roadweaver.generation;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import net.shiroha233.roadweaver.api.incoming.PlanningLifecycleListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 监听器随模组注册，跨存档保留。一次通知中增删的监听器从下一次通知起生效。 */
public final class InitialGenerationEvents {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/api");
    private static final CopyOnWriteArrayList<PlanningLifecycleListener> LISTENERS = new CopyOnWriteArrayList<>();

    private InitialGenerationEvents() {}

    public static void addListener(PlanningLifecycleListener listener) {
        if (listener == null) return;
        LISTENERS.add(listener);
        LOGGER.info("【生命周期监听器注册完成】 RoadWeaver api: lifecycle listener registered (total={})",
                LISTENERS.size());
    }

    public static void removeListener(PlanningLifecycleListener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    /** 兼容旧监听器。此事件表示道路侧预热步骤结束，河流服务的就绪状态由提供方发布。 */
    public static void fireRiversPrewarmed() {
        dispatch("河流预热完成", "onRiversPrewarmed", PlanningLifecycleListener::onRiversPrewarmed);
    }

    public static void fireInitialGenerationStart() {
        dispatch("道路初始生成开始", "onInitialGenerationStart", PlanningLifecycleListener::onInitialGenerationStart);
    }

    public static void fireInitialGenerationEnd(int requested, int built, int failed, long elapsedMillis) {
        var summary = new PlanningLifecycleListener.InitialGenerationSummary(requested, built, failed, elapsedMillis);
        dispatch("道路初始生成结束", "onInitialGenerationEnd", listener -> listener.onInitialGenerationEnd(summary));
    }

    /** 在调用线程依次通知。单个外部监听器运行失败或接口版本不匹配时继续通知其余监听器。 */
    private static void dispatch(String event, String method, Consumer<PlanningLifecycleListener> callback) {
        for (var listener : LISTENERS) {
            try {
                callback.accept(listener);
            } catch (RuntimeException | LinkageError failure) {
                LOGGER.warn("【{}回调失败】 RoadWeaver api: {} listener failed: {}", event, method, failure.toString());
            }
        }
    }

    public static int listenerCount() {
        return LISTENERS.size();
    }

    public static List<PlanningLifecycleListener> listenersSnapshot() {
        return List.copyOf(LISTENERS);
    }

    public static void clearListenersForTest() {
        LISTENERS.clear();
    }
}
