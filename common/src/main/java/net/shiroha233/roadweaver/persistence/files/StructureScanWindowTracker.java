/* 文件职责：结构扫描窗口的存档键和认领超时策略。 */
package net.shiroha233.roadweaver.persistence.files;

import java.util.Map;

/** 负秒数表示扫描中，正秒数表示完成，零值沿用旧档的立即重试语义。 */
final class StructureScanWindowTracker {
    private static final long CLAIM_TIMEOUT_SECONDS = 10 * 60;

    private StructureScanWindowTracker() {}

    /** 在结构存储的同步入口内调用，认领成功后由调用方保存状态。 */
    static boolean claim(Map<Long, Long> scans, long key, long now) {
        Long scannedAt = scans.get(key);
        if (scannedAt != null && (scannedAt > 0
                || scannedAt < 0 && now + scannedAt < CLAIM_TIMEOUT_SECONDS)) return false;
        scans.put(key, -now);
        return true;
    }

    static long windowKey(int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        long hash = 0xcbf29ce484222325L;
        hash = mixScanHash(hash, minChunkX);
        hash = mixScanHash(hash, minChunkZ);
        hash = mixScanHash(hash, maxChunkX);
        hash = mixScanHash(hash, maxChunkZ);
        return hash;
    }

    private static long mixScanHash(long hash, int value) {
        hash ^= value;
        hash *= 0x100000001b3L;
        return hash;
    }

}
