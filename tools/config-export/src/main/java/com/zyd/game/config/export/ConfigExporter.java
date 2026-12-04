package com.zyd.game.config.export;

import com.zyd.game.config.schema.SheetSchema;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * <b>把校验通过的配置写成产物</b>：每张表一个 {@code <表名>.jsonl}，外加一个 {@code manifest.jsonl}。
 *
 * <h2>为什么导出前必须「校验通过」</h2>
 * 写产物不做任何校验（见 {@link JsonlWriter} 的「调用前提」）。如果带着问题导出，
 * 会出现两种更糟的情况：值无法归一化时抛异常（导到一半失败），或者写出一份「看起来正常、
 * 其实少了几列」的产物。所以这里第一件事就是拒绝：<b>有问题就不导出</b>。
 *
 * <h2>为什么整批一起写，不按表单独写</h2>
 * 13 个模块之间可能有引用（{@code ref(...)}）。只导一部分会产出「引用了不存在的行」的产物，
 * 而那份产物在加载期才会炸。整批写 + 先校验，把这个问题挡在导出期。
 *
 * <h2>为什么清单最后写</h2>
 * 清单是「这批产物完整」的凭证：读取方看到清单存在，说明所有产物都已落盘。
 * 中途失败时清单不会被写出来 —— 这比「清单里少一行」更容易被发现。
 *
 * <p><b>并发</b>：无状态；同一目录并发导出由调用方串行化（这不是热路径）。
 */
public final class ConfigExporter {

    private ConfigExporter() {
    }

    /**
     * 导出一次校验的结果（一个工作簿）。
     *
     * <p>等价于 {@code exportAll(List.of(checked), outDir)}：清单里会带上目录里其它已存在的产物
     * （见 {@link #exportAll} 的「合并清单」说明）。
     *
     * @param checked 校验结果（必须 {@link ConfigChecker.Result#ok()}）
     * @param outDir  产物目录（不存在会创建）
     * @return 写出的文件与清单条目
     * @throws IOException              写不了
     * @throws IllegalStateException    校验没通过（拒绝导出）
     */
    public static Result export(ConfigChecker.Result checked, Path outDir) throws IOException {
        return exportAll(List.of(checked), outDir);
    }

    /**
     * <b>一次导出多个工作簿</b>：产物全部写完后，写<b>一份</b>合并清单。
     *
     * <h2>为什么必须合并清单</h2>
     * 清单是「这批产物完整」的凭证，读取方按表名在里面找条目（{@code JsonlManifest.verify}）。
     * 若每个工作簿各写一次清单，后一次会把前一次的条目覆盖掉 —— 那些产物还在磁盘上，
     * 却没有清单条目，加载时会报「清单里少一张表」。所以：<b>一次导出 = 一份清单</b>。
     *
     * <h2>合并规则（清单 = 目录里实际存在的产物）</h2>
     * <ul>
     *   <li>本次写出的表：用新的行数与 sha256；</li>
     *   <li>本次<b>没</b>写、但目录里已存在的 {@code *.jsonl}：按磁盘内容补一条（读出来算 sha256）；</li>
     *   <li>磁盘上不存在的表：不写条目（自愈 —— 删掉产物就等于删掉条目，不会留下指向空文件的清单）。</li>
     * </ul>
     * 这样「只导改动」时，未重导的产物不会因为清单被重写而失去条目。
     *
     * <h2>顺序与原子性</h2>
     * 先校验<b>全部</b>工作簿，任一有错误就一个文件都不写；然后写全部产物；清单最后写。
     * 中途失败时清单不会被写出来（比「清单里少一行」更容易被发现）。
     *
     * @param checked 各工作簿的校验结果（全部必须通过）
     * @param outDir  产物目录（不存在会创建）
     * @return 写出的文件、清单条目，以及内容发生变化（或新增）的表名
     * @throws IOException              写不了
     * @throws IllegalStateException    任一工作簿没通过 / 产物名跨工作簿重复 / 没有可导出的表
     */
    public static Result exportAll(List<ConfigChecker.Result> checked, Path outDir) throws IOException {
        if (checked == null || checked.isEmpty()) {
            throw new IllegalStateException("没有任何工作簿可导出");
        }
        for (ConfigChecker.Result result : checked) {
            if (!result.ok()) {
                throw new IllegalStateException("有 " + result.errors().size()
                        + " 条错误，拒绝导出（先修问题再导）：" + result.errors().get(0).format());
            }
        }

        Files.createDirectories(outDir);
        Map<String, byte[]> products = new LinkedHashMap<>();
        Map<String, Integer> rowCounts = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        for (ConfigChecker.Result result : checked) {
            for (String table : new TreeSet<>(result.schemas().keySet())) {
                SheetSchema schema = result.schemas().get(table);
                SheetGrid grid = result.grid(schema.sheetName());
                if (grid == null) {
                    throw new IllegalStateException("表「" + table + "」找不到网格（Sheet「"
                            + schema.sheetName() + "」）");
                }
                List<String> lines = JsonlWriter.render(schema, grid);
                byte[] bytes = JsonlWriter.toBytes(lines);
                String previous = sources.put(table, result.table().table());
                if (previous != null) {
                    // 两个工作簿产出同一个产物名：文件会互相覆盖，且清单里只能留一条。
                    throw new IllegalStateException("产物名「" + table + "」在多个工作簿里重复（"
                            + previous + " 与 " + result.table().table() + "）："
                            + "产物文件名会互相覆盖，必须给其中一个改 Sheet/@table");
                }
                products.put(table, bytes);
                rowCounts.put(table, lines.size());
            }
        }
        if (products.isEmpty()) {
            throw new IllegalStateException("没有任何表被绑定成功，没有可导出的产物");
        }

        List<Path> files = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        List<ManifestWriter.Entry> written = new ArrayList<>();
        for (Map.Entry<String, byte[]> product : products.entrySet()) {
            String table = product.getKey();
            byte[] bytes = product.getValue();
            Path file = outDir.resolve(table + ".jsonl");
            if (!sameBytes(file, bytes)) {
                changed.add(table);
            }
            Files.write(file, bytes);
            files.add(file);
            written.add(new ManifestWriter.Entry(table, file.getFileName().toString(),
                    rowCounts.get(table), ManifestWriter.sha256(bytes)));
        }

        List<ManifestWriter.Entry> entries = new ArrayList<>(written);
        for (Path existing : existingProducts(outDir)) {
            String table = existing.getFileName().toString().replaceFirst("\\.jsonl$", "");
            if (products.containsKey(table)) {
                continue;
            }
            byte[] bytes = Files.readAllBytes(existing);
            entries.add(new ManifestWriter.Entry(table, existing.getFileName().toString(),
                    countLines(bytes), ManifestWriter.sha256(bytes)));
        }

        byte[] manifest = ManifestWriter.render(entries);
        Path manifestFile = outDir.resolve(ManifestWriter.FILE_NAME);
        Files.write(manifestFile, manifest);
        return new Result(files, manifestFile, entries, List.copyOf(changed));
    }

    private static boolean sameBytes(Path file, byte[] bytes) throws IOException {
        return Files.isRegularFile(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes);
    }

    /** 目录里除清单之外的 {@code *.jsonl}（按文件名排序，保证清单顺序稳定）。 */
    private static List<Path> existingProducts(Path outDir) throws IOException {
        List<Path> result = new ArrayList<>();
        try (var stream = Files.list(outDir)) {
            for (Path path : stream.toList()) {
                String name = path.getFileName().toString();
                if (Files.isRegularFile(path) && name.endsWith(".jsonl")
                        && !ManifestWriter.FILE_NAME.equals(name)) {
                    result.add(path);
                }
            }
        }
        result.sort(java.util.Comparator.comparing(path -> path.getFileName().toString()));
        return result;
    }

    /** 产物一行一条记录（JSONL），所以行数 = 换行数。 */
    private static int countLines(byte[] bytes) {
        int lines = 0;
        for (byte b : bytes) {
            if (b == '\n') {
                lines++;
            }
        }
        return lines;
    }

    /**
     * 导出结果。
     *
     * @param files    写出的产物文件（按表名排序）
     * @param manifest 清单文件
     * @param entries  清单条目（含未重写但仍在目录里的产物）
     * @param changed  内容发生变化或本次新增的表名（差异摘要用）
     */
    public record Result(List<Path> files, Path manifest, List<ManifestWriter.Entry> entries,
                         List<String> changedTables) {
    }
}
