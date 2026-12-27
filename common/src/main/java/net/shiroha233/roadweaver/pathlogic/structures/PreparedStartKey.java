/* 文件职责：已准备的结构起点键：维度 + 种子 + 区块 + 来源 + 结构集。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.structure.StructureSet;

record PreparedStartKey(String dimension, long seed, long chunkKey, int source, Holder<StructureSet> structureSet) {
    /** 原生区块键的两半分别是 X 和 Z，直接异或会让同一斜线的起点挤进一个桶。 */
    @Override public int hashCode() {
        int world = 31 * java.util.Objects.hashCode(dimension) + Long.hashCode(seed);
        return 31 * (31 * world + source) + PredictedCandidateKey.identityHash(chunkKey, structureSet);
    }
}
