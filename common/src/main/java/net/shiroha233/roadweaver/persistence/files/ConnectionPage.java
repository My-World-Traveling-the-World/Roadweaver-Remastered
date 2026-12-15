/* 文件职责：按存档顺序保存大连接表，单条变化只写受影响的页。 */
package net.shiroha233.roadweaver.persistence.files;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import net.shiroha233.roadweaver.core.model.StructureConnection;

/** 主文件按顺序记录页号、槽位和摘要。每页只覆盖本次提交前未被引用的槽位。 */
final class ConnectionPage {
    // 非负数表示只改了该位置。页长可能因中插或删除而小于 SIZE。
    static final int UNCHANGED = -1;
    static final int COMPARE_ALL = -2;
    private static final int SIZE = 512;
    private static final Type PAGE_TYPE = new TypeToken<List<StructureConnection>>() {}.getType();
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
        return file(main, id, alternate);
    }

    private static Path file(Path main, int id, boolean alternate) {
        return main.resolveSibling(main.getFileName() + ".connections-" + id + (alternate ? "-1.json" : "-0.json"));
    }

    /** 主文件切换后才回收退出引用的页号。仍在使用的页保留双槽，便于下一次更新。 */
    static void retire(Path main, List<ConnectionPage> previous, List<ConnectionPage> current) {
        if (previous == null || previous == current || current != null && current.size() >= previous.size()) return;
        var live = new HashSet<Integer>();
        if (current != null) for (var page : current) live.add(page.id);
        for (var page : previous) {
            if (live.contains(page.id)) continue;
            for (int slot = 0; slot < 2; slot++) {
                var path = file(main, page.id, slot == 1);
                try {
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(path);
                } catch (IOException | SecurityException unavailable) {
                    // 提交已经生效，残页在页号复用时覆盖。
                    org.slf4j.LoggerFactory.getLogger("roadweaver").warn("【旧连接页暂时无法清理】 {}", path, unavailable);
                }
            }
        }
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

    /** 只更新状态或元数据时仍核对引用文件，跳过逐条比较。 */
    static List<ConnectionPage> stage(Path main, List<ConnectionPage> previous,
                                      List<StructureConnection> edges, int change, Gson gson) throws IOException {
        if (edges.isEmpty() || (previous == null && edges.size() <= SIZE)) return null;
        var old = previous == null ? List.<ConnectionPage>of() : previous;
        for (var page : old) {
            if (!Files.isRegularFile(page.file(main))) throw new IOException("缺少已提交的连接页 " + page.id);
        }
        if (previous != null && change == UNCHANGED) return previous;
        if (previous != null && change >= 0) {
            int start = 0;
            for (int i = 0; i < old.size(); i++) {
                var page = old.get(i);
                int end = start + page.entries.size();
                if (change < end) {
                    var pages = new ArrayList<>(old);
                    pages.set(i, write(main, page.id, !page.alternate, edges.subList(start, end), gson));
                    return pages;
                }
                start = end;
            }
            throw new IOException("连接更新位置超出已提交的分页范围");
        }
        return repaginate(main, old, edges, gson);
    }

    /** 从两端匹配完整旧页，插入或移除中间一条连接时，后续页沿用原来的边界和文件。 */
    private static List<ConnectionPage> repaginate(Path main, List<ConnectionPage> old,
            List<StructureConnection> edges, Gson gson) throws IOException {
        if (old.isEmpty()) Files.createDirectories(main.getParent());
        var reserved = new HashSet<Integer>();
        for (var page : old) reserved.add(page.id);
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
                pages.add(write(main, id, prior != null && !prior.alternate, slice, gson));
            }
            start = end;
        }
        pages.addAll(old.subList(suffix, old.size()));
        return pages;
    }

    private static ConnectionPage write(Path main, int id, boolean alternate,
            List<StructureConnection> slice, Gson gson) throws IOException {
        byte[] bytes = gson.toJson(slice, PAGE_TYPE).getBytes(StandardCharsets.UTF_8);
        var page = new ConnectionPage(id, alternate, Hashing.sha256().hashBytes(bytes).toString(), List.copyOf(slice));
        // 只重建主文件未引用的槽位。中断留下的半页下次重写，最后由主文件原子切换。
        var path = page.file(main);
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.delete(path);
            } catch (FileSystemException locked) {
                // 文件扫描器可能短暂占用备用槽，锁内仅让出一次，持续占用交给原提交重试流程。
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
                if (Thread.currentThread().isInterrupted()) throw locked;
                Files.deleteIfExists(path);
            }
        }
        Files.write(path, bytes, StandardOpenOption.CREATE_NEW);
        return page;
    }
}
