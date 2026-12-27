/* 文件职责：在原版下界化石生成昂贵的整列噪声之前，核实本列有没有合法落点。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.concurrent.CancellationException;
import java.util.function.IntPredicate;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.structures.NetherFossilStructure;

final class FossilStartColumn {
    private FossilStartColumn() {}

    /** 只复现原版确定的两次平面抽签和起始高度。结构集权重抽签使用另一份随机源。 */
    static boolean mayGenerate(Structure structure, ServerLevel level, ChunkPos chunk, long seed) {
        if (structure.getClass() != NetherFossilStructure.class) return true;
        var provider = ((NetherFossilStructure) structure).height;
        if (provider.getClass() != UniformHeight.class && provider.getClass() != ConstantHeight.class) return true;
        var chunks = level.getChunkSource();
        var generator = chunks.getGenerator();
        var random = new WorldgenRandom(new LegacyRandomSource(0));
        random.setLargeFeatureSeed(seed, chunk.x, chunk.z);
        int x = QuartPos.fromBlock(chunk.getMinBlockX() + random.nextInt(16));
        int z = QuartPos.fromBlock(chunk.getMinBlockZ() + random.nextInt(16));
        int top = provider.sample(random, new WorldGenerationContext(generator, level));
        var source = generator.getBiomeSource();
        var sampler = chunks.getGeneratorState().randomState().sampler();
        var allowed = structure.biomes();
        try {
            return anyAllowed(generator.getSeaLevel(), top,
                    y -> allowed.contains(source.getNoiseBiome(x, y, z, sampler)));
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            // 自定义群系源可能只接受实际落点的高度。取证失败时交还原生生成器。
            return true;
        }
    }

    /** 原版先将高度减一再查支撑面，只接受严格高于海平面的支撑面。遍历这个开区间内的所有群系格。 */
    static boolean anyAllowed(int sea, int top, IntPredicate allowed) {
        if ((long) top - sea <= 1) return false;
        int lowest = QuartPos.fromBlock(sea + 1);
        int highest = QuartPos.fromBlock(top - 1);
        for (int y = highest; y >= lowest; y--) {
            if (allowed.test(y)) return true;
        }
        return false;
    }
}
