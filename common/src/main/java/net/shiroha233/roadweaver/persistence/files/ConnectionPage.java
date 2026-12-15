/* 文件职责：按存档顺序保存大连接表，单条变化只写受影响的页。 */
package net.shiroha233.roadweaver.persistence.files;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.util.FileStorageIO;

/** 主文件按顺序记录页号、槽位和摘要。每页只覆盖本次提交前未被引用的槽位。 */
final class ConnectionPage {
    private static final int SIZE = 512;
    private final int id;
    private final boolean alternate;
    private final String sha256;
    private transient List<StructureConnection> entries;

    private ConnectionPage(int id, boolean alternate, String sha256, List<StructureConnection> entries) {
        this.id = id;
        this.alternate = alternate;
        this.sha256 = sha256;
        this.entries = entries;
    }

    private Path file(Path main) {
        return main.resolveSibling(main.getFileName() + ".connections-" + id + (alternate ? "-1.json" : "-0.json"));
    }

    static List<StructureConnection> load(Path main, List<ConnectionPage> pages, Gson gson) throws IOException {
        var result = new ArrayList<StructureConnection>();
        var ids = new HashSet<Integer>();
        for (var page : pages) {
            if (page.id < 0 || !ids.add(page.id)) throw new IOException("连接分页编号无效或重复");
            var bytes = Files.readAllBytes(page.file(main));
            if (!Hashing.sha256().hashBytes(bytes).toString().equals(page.sha256)) {
                throw new IOException("连接分页内容与提交记录不一致，页号 " + page.id);
            }
            page.entries = List.of(gson.fromJson(new String(bytes, StandardCharsets.UTF_8), StructureConnection[].class));
            result.addAll(page.entries);
        }
        return result;
    }

    /** 从两端匹配完整旧页，插入或移除中间一条连接时，后续页沿用原来的边界和文件。 */
    static List<ConnectionPage> stage(Path main, List<ConnectionPage> previous,
                                      List<StructureConnection> edges, Gson gson) throws IOException {
        if (edges.isEmpty() || (previous == null && edges.size() <= SIZE)) return null;
        var old = previous == null ? List.<ConnectionPage>of() : previous;
        var reserved = new HashSet<Integer>();
        for (var page : old) {
            if (!Files.isRegularFile(page.file(main))) throw new IOException("缺少已提交的连接页 " + page.id);
            reserved.add(page.id);
        }
        var pages = new ArrayList<ConnectionPage>();
        int start = 0;
        for (var page : old) {
            int end = start + page.entries.size();
            if (end > edges.size() || !page.entries.equals(edges.subList(start, end))) break;
            pages.add(page);
            start = end;
        }
        int limit = edges.size();
        int suffix = old.size();
        while (suffix > pages.size()) {
            var page = old.get(suffix - 1);
            int from = limit - page.entries.size();
            if (from < start || !page.entries.equals(edges.subList(from, limit))) break;
            suffix--;
            limit = from;
        }
        // 新增连接溢出当前页时先填相邻的半页，连续中插或尾部追加都不会每条创建一页。
        if (limit - start > (suffix - pages.size()) * SIZE) {
            if (suffix < old.size() && old.get(suffix).entries.size() < SIZE) {
                limit += old.get(suffix++).entries.size();
            } else if (!pages.isEmpty() && pages.getLast().entries.size() < SIZE) {
                start -= pages.removeLast().entries.size();
            }
        }
        int spare = 0;
        while (start < limit) {
            var prior = pages.size() < suffix ? old.get(pages.size()) : null;
            int end = Math.min(limit, start + SIZE);
            var slice = edges.subList(start, end);
            if (prior != null && prior.entries.equals(slice)) {
                pages.add(prior);
            } else {
                while (reserved.contains(spare)) spare++;
                int id = prior == null ? spare++ : prior.id;
                byte[] bytes = gson.toJson(slice).getBytes(StandardCharsets.UTF_8);
                var page = new ConnectionPage(id, prior != null && !prior.alternate,
                        Hashing.sha256().hashBytes(bytes).toString(), List.copyOf(slice));
                FileStorageIO.writeBytesAtomic(page.file(main), bytes);
                pages.add(page);
            }
            start = end;
        }
        pages.addAll(old.subList(suffix, old.size()));
        return pages;
    }
}
