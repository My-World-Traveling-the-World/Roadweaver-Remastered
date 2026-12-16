/* 文件职责：在 v3 台账中追加带提交边界的施工批次，重开时排除未写完的尾批。 */
package net.shiroha233.roadweaver.persistence;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;

/** 批次边界使用注释行，旧版读者仍能识别每一条施工记录。 */
final class RoadConstructionLedgerBatches {
    private static final String START = "\n#rw-begin\n";
    private static final String END = "#rw-end ";

    private RoadConstructionLedgerBatches() {}

    static String frame(String entries) {
        return START + entries + END + checksum(entries) + "\n";
    }

    private static long checksum(String entries) {
        CRC32 crc = new CRC32();
        crc.update(entries.getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }

    static void append(Path path, long offset, String batch) throws IOException {
        var bytes = StandardCharsets.UTF_8.encode(batch);
        try (var channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            if (channel.size() != offset) throw new IOException("施工台账长度发生变化");
            channel.position(offset);
            while (bytes.hasRemaining()) channel.write(bytes);
        }
    }

    static boolean hasBatches(String contents) {
        return contents.contains(START);
    }

    /** 完整提交的批次须校验通过。只有文件末尾缺少提交行时才允许恢复前缀。 */
    static int committedEnd(String contents) {
        int begin = contents.indexOf(START);
        while (begin >= 0) {
            int body = begin + START.length();
            int end = contents.indexOf(END, body);
            if (end < 0) return begin;
            int newline = contents.indexOf('\n', end);
            if (newline < 0) return begin;
            long expected = Long.parseLong(contents.substring(end + END.length(), newline));
            if (checksum(contents.substring(body, end)) != expected) {
                throw new IllegalArgumentException("施工台账增量校验失败");
            }
            begin = contents.indexOf(START, newline);
        }
        return contents.length();
    }
}
