/* 文件职责：在告示牌解码前补齐四行文本，保留有效行与过滤后的独立内容。 */
package net.shiroha233.roadweaver.decoration.text;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;

public final class SignTextRepair {
    private SignTextRepair() {}

    public static void sanitizeSide(CompoundTag root, String key) {
        if (!root.contains(key, CompoundTag.TAG_COMPOUND)) return;
        CompoundTag text = root.getCompound(key);
        sanitizeLines(text, "messages");
        if (text.contains("filtered_messages")) sanitizeLines(text, "filtered_messages");
    }

    /** 裸 JSON null 不能解码成文字。带引号的同名字符串是玩家正文，原样保留。 */
    private static void sanitizeLines(CompoundTag text, String key) {
        ListTag lines = text.getList(key, StringTag.TAG_STRING);
        ListTag fixed = lines;
        if (lines.size() != 4) {
            fixed = new ListTag();
            for (int row = 0; row < 4; row++) {
                fixed.add(row < lines.size() ? lines.get(row) : StringTag.valueOf("\"\""));
            }
        }
        for (int row = 0; row < 4; row++) {
            String value = fixed.getString(row).strip();
            if (!value.isEmpty() && !value.equals("null")) continue;
            if (fixed == lines) fixed = lines.copy();
            fixed.set(row, StringTag.valueOf("\"\""));
        }
        if (fixed != lines) text.put(key, fixed);
    }
}
