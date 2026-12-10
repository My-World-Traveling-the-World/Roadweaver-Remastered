/* 文件职责：用反射接 DensityGraph 相关 API 的兼容层（隔离上游版本差异）。 */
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

    /** Minecraft 1.21.1 Loom official/intermediary/named映射中的字段与无参访问器。 */
    private static final java.util.Map<String, String[]> FABRIC_ALIASES = java.util.Map.ofEntries(
            java.util.Map.entry("net.minecraft.class_5822#minLimitNoise", new String[]{"field_28774"}),
            java.util.Map.entry("net.minecraft.class_5822#maxLimitNoise", new String[]{"field_28775"}),
            java.util.Map.entry("net.minecraft.class_5822#mainNoise", new String[]{"field_28776"}),
            java.util.Map.entry("net.minecraft.class_5822#xzMultiplier", new String[]{"field_38271"}),
            java.util.Map.entry("net.minecraft.class_5822#yMultiplier", new String[]{"field_38272"}),
            java.util.Map.entry("net.minecraft.class_5822#xzFactor", new String[]{"field_38273"}),
            java.util.Map.entry("net.minecraft.class_5822#yFactor", new String[]{"field_38274"}),
            java.util.Map.entry("net.minecraft.class_5822#smearScaleMultiplier", new String[]{"field_38275"}),
            java.util.Map.entry("net.minecraft.class_3537#amplitudes", new String[]{"field_26445","method_38478"}),
            java.util.Map.entry("net.minecraft.class_3537#firstOctave", new String[]{"field_34758","method_38477"}),
            java.util.Map.entry("net.minecraft.class_3537#lowestFreqInputFactor", new String[]{"field_20660"}),
            java.util.Map.entry("net.minecraft.class_3537#lowestFreqValueFactor", new String[]{"field_20659"}),
            java.util.Map.entry("net.minecraft.class_3537#maxValue", new String[]{"field_36632","method_40555"}),
            java.util.Map.entry("net.minecraft.class_3537#noiseLevels", new String[]{"field_15744"}),
            java.util.Map.entry("net.minecraft.class_3756#p", new String[]{"field_16590"}),
            java.util.Map.entry("net.minecraft.class_5216#first", new String[]{"field_24176"}),
            java.util.Map.entry("net.minecraft.class_5216#second", new String[]{"field_24177"}),
            java.util.Map.entry("net.minecraft.class_5216#valueFactor", new String[]{"field_24175"}),
            java.util.Map.entry("net.minecraft.class_6492$class_6494#value", new String[]{"comp_228"}),
            java.util.Map.entry("net.minecraft.class_6492$class_6738#coordinate", new String[]{"comp_229"}),
            java.util.Map.entry("net.minecraft.class_6492$class_6738#derivatives", new String[]{"comp_232"}),
            java.util.Map.entry("net.minecraft.class_6492$class_6738#locations", new String[]{"comp_230"}),
            java.util.Map.entry("net.minecraft.class_6492$class_6738#values", new String[]{"comp_231"}),
            java.util.Map.entry("net.minecraft.class_6910$class_7270#noise", new String[]{"comp_663"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6917#argument1", new String[]{"comp_375"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6917#argument2", new String[]{"comp_376"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6917#type", new String[]{"comp_374"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6920#input", new String[]{"comp_379"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6922#input", new String[]{"comp_380"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6923#value", new String[]{"comp_381"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6924#islandNoise", new String[]{"field_36554"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6925#input", new String[]{"comp_380"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6925#type", new String[]{"comp_382"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6927#wrapped", new String[]{"comp_469"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6929#argument", new String[]{"comp_386"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6929#input", new String[]{"comp_380"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6929#specificType", new String[]{"comp_385"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6931#noise", new String[]{"comp_387"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6931#xzScale", new String[]{"comp_388"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6931#yScale", new String[]{"comp_389"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6933#input", new String[]{"comp_390"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6933#maxExclusive", new String[]{"comp_392"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6933#minInclusive", new String[]{"comp_391"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6933#whenInRange", new String[]{"comp_393"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6933#whenOutOfRange", new String[]{"comp_394"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6934#offsetNoise", new String[]{"comp_395"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6937#offsetNoise", new String[]{"comp_395"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6938#offsetNoise", new String[]{"comp_395"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6940#noise", new String[]{"comp_664"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6940#shiftX", new String[]{"comp_396"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6940#shiftY", new String[]{"comp_397"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6940#shiftZ", new String[]{"comp_398"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6940#xzScale", new String[]{"comp_399"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6940#yScale", new String[]{"comp_400"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6944#input", new String[]{"comp_379"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6944#noise", new String[]{"comp_665"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6944#rarityValueMapper", new String[]{"comp_408"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6945#fromValue", new String[]{"comp_412"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6945#fromY", new String[]{"comp_410"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6945#toValue", new String[]{"comp_413"}),
            java.util.Map.entry("net.minecraft.class_6916$class_6945#toY", new String[]{"comp_411"}),
            java.util.Map.entry("net.minecraft.class_6916$class_7051#function", new String[]{"comp_468"}),
            java.util.Map.entry("net.minecraft.class_6916$class_7076#spline", new String[]{"comp_526"}),
            java.util.Map.entry("net.minecraft.class_6916$class_7076$class_7135#function", new String[]{"comp_536"}));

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
