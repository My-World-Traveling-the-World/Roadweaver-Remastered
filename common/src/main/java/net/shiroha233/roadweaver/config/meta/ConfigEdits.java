/* 文件职责：跨分类、筛选和屏幕缩放保留配置草稿。 */
package net.shiroha233.roadweaver.config.meta;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 快捷入口和完整列表共享同一份编辑记录，保留尚未输完的数值。 */
public final class ConfigEdits {
    public static final List<String> QUICK = List.of("roadAppearance.roadsEnabled",
            "planning.initialPlanRadiusChunks", "planning.dynamicPlanEnabled", "roadAppearance.roadWidth",
            "bridge.enabled", "roadAppearance.landTunnelEnabled");
    private final Map<String, Object> changes = new LinkedHashMap<>();
    private final Map<String, String> errors = new HashMap<>();

    public Object value(ConfigOption option) {
        Object edited = changes.get(option.id());
        return edited == null ? option.value() : edited;
    }

    public void set(ConfigOption option, Object value) {
        if (!option.accepts(value)) throw new IllegalArgumentException(option.id());
        errors.remove(option.id());
        if (value.equals(option.value())) changes.remove(option.id());
        else changes.put(option.id(), value);
    }

    public void number(ConfigOption option, String text) {
        try {
            if (option.key().type() == ConfigType.INT) set(option, Integer.valueOf(text.trim()));
            else set(option, Double.valueOf(text.trim()));
        } catch (IllegalArgumentException invalid) {
            changes.remove(option.id());
            errors.put(option.id(), text);
        }
    }

    public String input(ConfigOption option) {
        return errors.getOrDefault(option.id(), value(option).toString());
    }

    public void step(ConfigOption option, int direction) {
        ConfigKey key = option.key();
        Number current = (Number) value(option);
        if (key.type() == ConfigType.DOUBLE) {
            double amount = key.max().doubleValue() <= 1 || Math.abs(current.doubleValue()) < .1 ? .01 : .1;
            double next = BigDecimal.valueOf(current.doubleValue()).add(BigDecimal.valueOf(amount * direction)).doubleValue();
            set(option, Math.clamp(next, key.min().doubleValue(), key.max().doubleValue()));
            return;
        }
        int amount = option.id().equals("roadAppearance.roadWidth") ? 2 : 1;
        int minPositive = switch (option.id()) {
            case "planning.coarsePathWaitTimeoutMs" -> 10_000;
            case "planning.localRepairWindowClusterRadiusBlocks" -> 8;
            default -> 1;
        };
        int next = Math.clamp(current.longValue() + amount * direction, key.min().intValue(), key.max().intValue());
        if (next > 0 && next < minPositive) next = direction > 0 ? minPositive : 0;
        set(option, next);
    }

    public boolean invalid(ConfigOption option) { return errors.containsKey(option.id()); }
    public boolean changed(ConfigOption option) { return changes.containsKey(option.id()) || invalid(option); }
    public int size() { return changes.size() + errors.size(); }
    public boolean valid() { return errors.isEmpty(); }

    /** 结构选择页可单独保存，提交前只把改过的项合入最新配置快照。 */
    public void apply(List<ConfigOption> bindings) {
        if (!valid()) throw new IllegalStateException("配置草稿仍有非法值");
        for (var option : bindings) {
            Object value = changes.get(option.id());
            if (value != null) option.save(value);
        }
    }
}
