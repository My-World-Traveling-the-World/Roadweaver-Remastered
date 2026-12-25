/* 文件职责：用不可调用内容哈希的键检验弱身份和容量语义。 */
package net.shiroha233.roadweaver.util;
import org.junit.jupiter.api.Test;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
class WeakIdentityCacheTest {
    static class Key {
        @Override public int hashCode() { throw new AssertionError("内容哈希不应被调用"); }
        @Override public boolean equals(Object other) { return other instanceof Key; }
    }
    @Test void identityLookupNeverCallsContentHashAndKeepsEqualInstancesDistinct() {
        var cache = new WeakIdentityCache<Key,String>(2);
        var a = new Key(); var b = new Key(); var c = new Key();
        cache.put(a,"a"); cache.put(b,"b");
        assertEquals("a", cache.get(a)); assertEquals("b", cache.get(b));
        assertNull(cache.get(c));
        assertFalse(cache.containsKey(c)); assertTrue(cache.containsKey(a));
        try {
            var lookupField=WeakIdentityCache.class.getDeclaredField("lookup"); lookupField.setAccessible(true);
            var lookup=lookupField.get(cache);
            var valueField=lookup.getClass().getDeclaredField("value"); valueField.setAccessible(true);
            assertNull(valueField.get(lookup),"复用查询键不能跨调用强持有道路");
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }

        cache.put(a,"updated"); assertEquals(2,cache.size());
        cache.put(c,"c"); assertEquals(2,cache.size());
        assertEquals("updated",cache.get(a)); assertNull(cache.get(b)); assertEquals("c",cache.get(c));
        cache.clear(); assertEquals(0,cache.size());
    }
    @Test void frequentlyReadIdentitySurvivesAStreamBeyondCapacity() {
        var cache = new WeakIdentityCache<Key, Object>(128);
        var held = new java.util.ArrayList<Key>();
        var hot = new Key();
        var expected = new Object();
        cache.put(hot, expected);
        int rebuilt = 0;
        for (int i = 0; i < 300; i++) {
            var cold = new Key();
            held.add(cold);
            cache.put(cold, new Object());
            if (cache.get(hot) != expected) {
                rebuilt++;
                cache.put(hot, expected);
            }
        }
        System.out.printf("CACHE_HOT_STREAM cache=WeakIdentityCache cold=300 hotRebuilds=%d size=%d%n",
                rebuilt, cache.size());
        assertEquals(0, rebuilt, "冷项流只能逐项淘汰，不能误清每次都访问的热项");
        assertEquals(128, cache.size());
        assertEquals(300, held.size());
    }
    @Test void oldCollectedReferenceCannotRemoveTheSameIdentityAfterReadmission() throws Exception {
        var cache = new WeakIdentityCache<Key, String>(1);
        var a = new Key();
        var b = new Key();
        cache.put(a, "old");
        var field = WeakIdentityCache.class.getDeclaredField("values");
        field.setAccessible(true);
        var values = (Map<?, ?>) field.get(cache);
        var old = (Reference<?>) values.keySet().iterator().next();
        cache.put(b, "other");
        cache.put(a, "new");
        old.clear();
        assertTrue(old.enqueue());
        assertEquals(1, cache.size());
        assertEquals("new", cache.get(a), "已经淘汰的弱键入队不能误删重新入表的新引用");
        assertThrows(NullPointerException.class, () -> cache.put(null, "invalid"));
        assertEquals("new", cache.get(a), "无效输入不得先驱逐已有项");
    }
    @Test void concurrentAccessRemainsBoundedWithoutLeakingTheReusableLookup() throws Exception {
        var cache = new WeakIdentityCache<Key, Integer>(32);
        var held = java.util.stream.IntStream.range(0, 256).mapToObj(i -> new Key()).toList();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int worker = 0; worker < 8; worker++) {
                int start = worker * 32;
                tasks.add(() -> {
                    for (int i = start; i < start + 32; i++) {
                        cache.put(held.get(i), i);
                        var value = cache.get(held.get(i));
                        if (value != null) {
                            assertEquals(i, value.intValue());
                        }
                    }
                    return null;
                });
            }
            for (var result : workers.invokeAll(tasks)) {
                result.get();
            }
        }
        assertTrue(cache.size() <= 32);
        var lookupField = WeakIdentityCache.class.getDeclaredField("lookup");
        lookupField.setAccessible(true);
        var lookup = lookupField.get(cache);
        var valueField = lookup.getClass().getDeclaredField("value");
        valueField.setAccessible(true);
        assertNull(valueField.get(lookup));
    }
    @Test void queuedWeakKeysAreRemovedWithoutDependingOnGcScheduling() throws Exception {
        var cache = new WeakIdentityCache<Key,String>(4);
        var a = new Key(); var b = new Key(); cache.put(a,"a"); cache.put(b,"b");
        Field field = WeakIdentityCache.class.getDeclaredField("values"); field.setAccessible(true);
        Map<?,?> entries = (Map<?,?>)field.get(cache);
        Reference<?> reference = (Reference<?>)entries.keySet().iterator().next();
        // 主动入队检验真实排空路径，避免靠GC时序写偶发测试；另一个键仍应存在。
        reference.clear(); assertTrue(reference.enqueue()); assertEquals(1,cache.size());
        assertEquals(1, (cache.get(a)==null ? 0 : 1)+(cache.get(b)==null ? 0 : 1));
    }
}
