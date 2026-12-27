/* 文件职责：用原版四行解码器验证坏文本按行修复，确保有效样式和过滤字段不丢失。 */
package net.shiroha233.roadweaver.decoration.text;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.level.block.entity.SignText;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SignTextRepairTest {
    @Test
    void nullsFailVanillaCodecButQuotedNullAndRichTextSurvive() {
        CompoundTag root = new CompoundTag();
        CompoundTag side = new CompoundTag();
        root.put("front_text", side);
        var lines = new ListTag();
        String rich = "{\"text\":\"驿站\",\"bold\":true}";
        for (String value : new String[]{"null", rich, "  ", "\"null\""}) lines.add(StringTag.valueOf(value));
        side.put("messages", lines);
        assertTrue(SignText.DIRECT_CODEC.parse(NbtOps.INSTANCE, side).isError());
        var filtered = new ListTag();
        filtered.add(StringTag.valueOf("\"地图\""));
        side.put("filtered_messages", filtered);
        SignTextRepair.sanitizeSide(root, "front_text");
        var decoded = SignText.DIRECT_CODEC.parse(NbtOps.INSTANCE, side).getOrThrow();
        assertEquals("", decoded.getMessage(0, false).getString());
        assertEquals("地图", decoded.getMessage(0, true).getString());
        assertEquals("null", decoded.getMessage(3, false).getString());
        assertTrue(decoded.getMessage(1, false).getStyle().isBold());
        var repaired = side.get("messages");
        SignTextRepair.sanitizeSide(root, "front_text");
        assertSame(repaired, side.get("messages"));
    }
}
