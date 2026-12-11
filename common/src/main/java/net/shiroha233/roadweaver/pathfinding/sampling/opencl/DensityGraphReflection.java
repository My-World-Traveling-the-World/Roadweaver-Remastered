/* 文件职责：读取密度图节点及噪声状态，衔接开发命名、Fabric运行命名和可选模组对象。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import net.minecraft.world.level.levelgen.DensityFunction;

final class DensityGraphReflection {
    private DensityGraphReflection() {}

    static Object read(Object owner, String name) {
        if (owner == null || name == null || name.isBlank()) {
            return null;
        }
        Object value = readExact(owner, name);
        if (value != null) {
            return value;
        }
        for (String alias : aliases(owner, name)) {
            value = readExact(owner, alias);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** 反射解包C2ME编译噪声图的原始fallback，保持未安装C2ME时仍可加载。 */
    static DensityFunction unwrapC2meCompiledDensity(DensityFunction function) {
        if (function == null) {
            return null;
        }
        String name = function.getClass().getName();
        if (!name.startsWith("com.ishland.c2me.opts.dfc.common.gen.")) {
            return function;
        }
        Object fallback = invokeNoArgInHierarchy(function, "getFallback");
        return fallback instanceof DensityFunction density ? density : function;
    }

    static Object readRecord(Object owner, int componentIndex) {
        if (owner == null || componentIndex < 0 || !owner.getClass().isRecord()) {
            return null;
        }
        RecordComponent[] components = owner.getClass().getRecordComponents();
        if (componentIndex >= components.length) {
            return null;
        }
        try {
            Method accessor = components[componentIndex].getAccessor();
            accessor.setAccessible(true);
            return accessor.invoke(owner);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static double readRecordDouble(Object owner, int componentIndex, double fallback) {
        Object value = readRecord(owner, componentIndex);
        return value instanceof Number number ? number.doubleValue() : fallback;
    }

    static int readRecordInt(Object owner, int componentIndex, int fallback) {
        Object value = readRecord(owner, componentIndex);
        return value instanceof Number number ? number.intValue() : fallback;
    }

    static Object readField(Object owner, Class<?> expectedType, int ordinal) {
        if (owner == null || expectedType == null || ordinal < 0) {
            return null;
        }
        int match = 0;
        Class<?> type = owner.getClass();
        while (type != null) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Class<?> fieldType = field.getType();
                boolean compatible = expectedType.isPrimitive()
                        ? expectedType == fieldType
                        : expectedType.isAssignableFrom(fieldType);
                if (!compatible) {
                    continue;
                }
                if (match++ != ordinal) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    return field.get(owner);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            type = type.getSuperclass();
        }
        return null;
    }

    static double readFieldDouble(Object owner, int ordinal, double fallback) {
        Object value = readField(owner, double.class, ordinal);
        return value instanceof Number number ? number.doubleValue() : fallback;
    }

    static int readFieldInt(Object owner, int ordinal, int fallback) {
        Object value = readField(owner, int.class, ordinal);
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static Object readExact(Object owner, String name) {
        Object value = readAccessor(owner, name);
        if (value != null) {
            return value;
        }
        Class<?> type = owner.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Object invokeNoArgInHierarchy(Object owner, String name) {
        Class<?> type = owner.getClass();
        while (type != null) {
            try {
                Method method = type.getDeclaredMethod(name);
                method.setAccessible(true);
                return method.invoke(owner);
            } catch (NoSuchMethodException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 1.21.1中仍按名称读取的噪声字段；record节点和噪声表分别按组件顺序、字段类型读取。 */
    private static final java.util.Map<String, String[]> FABRIC_ALIASES = java.util.Map.ofEntries(
            java.util.Map.entry("net.minecraft.class_5822#minLimitNoise", new String[]{"field_28774"}),
            java.util.Map.entry("net.minecraft.class_5822#maxLimitNoise", new String[]{"field_28775"}),
            java.util.Map.entry("net.minecraft.class_5822#mainNoise", new String[]{"field_28776"}),
            java.util.Map.entry("net.minecraft.class_5822#xzMultiplier", new String[]{"field_38271"}),
            java.util.Map.entry("net.minecraft.class_5822#yMultiplier", new String[]{"field_38272"}),
            java.util.Map.entry("net.minecraft.class_5822#xzFactor", new String[]{"field_38273"}),
            java.util.Map.entry("net.minecraft.class_5822#yFactor", new String[]{"field_38274"}),
            java.util.Map.entry("net.minecraft.class_5822#smearScaleMultiplier", new String[]{"field_38275"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6924#islandNoise", new String[]{"field_36554"}));

    private static String[] aliases(Object owner, String name) {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            String[] names = FABRIC_ALIASES.get(type.getName() + "#" + name);
            if (names != null) return names;
        }
        return new String[0];
    }

    private static Object readAccessor(Object owner, String name) {
        try {
            Method method = owner.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            return method.invoke(owner);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static double readDouble(Object owner, String name, double fallback) {
        Object value = read(owner, name);
        return value instanceof Number number ? number.doubleValue() : fallback;
    }

    static int readInt(Object owner, String name, int fallback) {
        Object value = read(owner, name);
        return value instanceof Number number ? number.intValue() : fallback;
    }
}
