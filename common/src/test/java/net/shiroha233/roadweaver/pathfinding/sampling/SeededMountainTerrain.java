/* 文件职责：用独立种子的主世界噪声导出高山回放输入，按原版单列算法复核锁高端点。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

/** 仅覆盖原版裸地形。按区块顺序写出，两个端点都要与生成器的地面及水面高度一致。 */
public final class SeededMountainTerrain {
    private SeededMountainTerrain() {}

    private record Sample(long seed, int centerX, int centerZ, int radius, int x, int z, int endX, int endZ) {}

    private static final List<Sample> SAMPLES = List.of(
            new Sample(42, 4928, 1728, 256, 4928, 1728, 4848, 1792),
            new Sample(9282026, 6016, 11904, 128, 6048, 11872, 6096, 11936),
            new Sample(20261213, 2560, -13056, 128, 2544, -13104, 2544, -13024));

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("需要一个新的输出目录");
        var directory = Files.createDirectory(Path.of(args[0]));
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createLookup();
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var biomes = MultiNoiseBiomeSource.createFromPreset(registries
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        var generator = new NoiseBasedChunkGenerator(biomes, settings);
        var height = LevelHeightAccessor.create(-64, 384);
        for (var sample : SAMPLES) {
            var random = RandomState.create(settings.value(), registries.lookupOrThrow(Registries.NOISE), sample.seed());
            var sampler = NoiseChunkHeightSampler.create(height, settings.value(), random);
            var csv = directory.resolve(sample.seed() + ".csv");
            try (var out = Files.newBufferedWriter(csv, StandardOpenOption.CREATE_NEW)) {
                out.write("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
                for (int x = sample.centerX() - sample.radius(); x < sample.centerX() + sample.radius(); x += 16) {
                    for (int z = sample.centerZ() - sample.radius(); z < sample.centerZ() + sample.radius(); z += 16) {
                        var chunk = sampler.sampleChunk(x >> 4, z >> 4);
                        for (int i = 0; i < AccurateHeightChunk.COLUMN_COUNT; i++) {
                            int px = x + (i & 15), pz = z + (i >> 4);
                            int surface = chunk.worldSurfaceWgAt(i) - 1;
                            int floor = chunk.oceanFloorWgAt(i) - 1;
                            if (px == sample.x() && pz == sample.z() || px == sample.endX() && pz == sample.endZ()) {
                                if (surface != generator.getBaseHeight(px, pz, Heightmap.Types.WORLD_SURFACE_WG, height, random) - 1
                                        || floor != generator.getBaseHeight(px, pz, Heightmap.Types.OCEAN_FLOOR_WG, height, random) - 1) {
                                    throw new IllegalStateException("端点与原版列高不符 " + sample.seed() + " " + px + "," + pz);
                                }
                            }
                            var biome = biomes.getNoiseBiome(px >> 2, floor >> 2, pz >> 2, random.sampler())
                                    .unwrapKey().orElseThrow().location();
                            out.write(px + "," + pz + "," + surface + "," + floor + "," + (surface > floor)
                                    + "," + (surface - floor) + "," + biome + "\n");
                        }
                    }
                }
            }
            System.out.println(csv + " --both-directions " + sample.x() + " " + sample.z()
                    + " " + sample.endX() + " " + sample.endZ());
        }
    }
}
