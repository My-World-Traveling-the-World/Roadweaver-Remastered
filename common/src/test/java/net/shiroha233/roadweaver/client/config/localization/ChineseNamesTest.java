/* 文件职责：核对资源词典优先级及目录节点名称的既有转换规则。 */
package net.shiroha233.roadweaver.client.config.localization;

import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.config.structure.StructureEntry;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChineseNamesTest {
    @Test
    void resourceNamesAndDictionaryRemainAvailableAfterDataExtraction() {
        assertEquals("原版", ChineseRoadWeaverNames.modName(" MINECRAFT ", "fallback"));
        assertEquals("桥梁", ChineseRoadWeaverNames.structureIdName("abridged:bridge", "fallback"));
        assertEquals("黑森林补给贮藏点", ChineseRoadWeaverNames.structureIdName("test:supply_cache/dark", "fallback"));
        assertTrue(ChineseRoadWeaverNames.pathNodeName("test", "acacia_unknown").contains("金合欢"));
    }

    @Test
    void leafNamesUseTheCallerProvidedNodeAndUnknownLabelsKeepTheirSpelling() {
        var entry = new StructureEntry(ResourceLocation.fromNamespaceAndPath("test", "large/oak_village"), "", false);
        assertEquals(ChineseRoadWeaverNames.pathNodeName("test", "oak"), ChineseRoadWeaverNames.leafName(entry, "oak"));
        assertEquals("UnlistedLabel", ChineseRoadWeaverNames.pathNodeName("test", "UnlistedLabel"));
        assertNull(ChineseRoadWeaverNames.leafName(null, null));
    }
}
