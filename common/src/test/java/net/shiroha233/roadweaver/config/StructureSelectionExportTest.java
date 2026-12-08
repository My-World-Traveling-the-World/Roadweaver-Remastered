/* 文件职责：核对结构选择器的全不选、默认村庄与显式排除的配置导出。 */
package net.shiroha233.roadweaver.config;

import java.util.List;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.config.structure.StructureDiscoveryService;
import net.shiroha233.roadweaver.config.structure.StructureEntry;
import net.shiroha233.roadweaver.config.structure.StructureSelectionConfig;
import net.shiroha233.roadweaver.config.structure.StructureTagEntry;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StructureSelectionExportTest {
    @Test
    void noSelectionExportsEveryDiscoveredStructureAsExcluded() throws Exception {
        var field = StructureDiscoveryService.class.getDeclaredField("cachedResult");
        field.setAccessible(true);
        Object previous = field.get(null);
        var village = new StructureEntry(ResourceLocation.parse("minecraft:village_plains"), "村庄", true);
        var outpost = new StructureEntry(ResourceLocation.parse("minecraft:pillager_outpost"), "前哨站", true);
        var tag = new StructureTagEntry(ResourceLocation.parse("minecraft:village"), "村庄", List.of(village));
        field.set(null, new StructureDiscoveryService.DiscoveryResult(List.of(tag), List.of(village, outpost)));
        try {
            var constructor = StructureSelectionConfig.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            var selection = constructor.newInstance();
            selection.enableDefaultVillages();
            selection.clearAll();
            assertTrue(selection.toWhitelist().isEmpty());
            assertEquals(java.util.Set.of(village.id().toString(), outpost.id().toString()),
                    java.util.Set.copyOf(selection.toBlacklist()));
            selection.enableDefaultVillages();
            assertEquals(List.of("#minecraft:village"), selection.toWhitelist());
            assertTrue(selection.toBlacklist().isEmpty(), "恢复默认后清除全不选导出的排除项");
            selection.disableStructure(village.id().toString());
            assertEquals(List.of(village.id().toString()), selection.toBlacklist());
        } finally {
            field.set(null, previous);
        }
    }
}
