package com.zyd.game.config.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.zyd.game.config.gen.Tables;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>装载一份配置产物</b>：先按清单校验，再把各表解析成强类型对象。
 *
 * <h2>两道校验，缺一不可</h2>
 * <ul>
 *   <li>装载前：{@link ConfigManifest#verify} 遍历清单，逐个文件比对字节数与 sha256
 *       —— 拦「整份产物不对」；</li>
 *   <li>装载时：每读一个文件都再比对一次清单里的哈希 —— 拦「校验之后、读取之前文件被换掉」
 *       这种极窄的窗口（热更与装载并发时可能发生）。</li>
 * </ul>
 * 第二道看起来重复，但它的成本只有一次内存哈希；而漏掉它的后果是
 * <b>用一份未校验的数据跑起整个进程</b>，之后所有异常都指向业务代码。
 *
 * <h2>失败即中止，不降级</h2>
 * 任一文件缺失、哈希不符、JSON 解析失败，都抛 {@link ConfigTableException}，
 * 调用方必须中止本次装载并保留旧快照 —— 不允许「跳过坏表继续跑」。
 * 配置是所有人共用的定义，少一张表意味着某些对象「悄悄不存在」，比启动失败难查得多。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。返回的 {@link LoadedConfig} 不可变，可跨线程共享。
 */
public final class ConfigTablesLoader {

    private ConfigTablesLoader() {
    }

    /**
     * 一次装载的结果。
     *
     * @param snapshotId 清单的内容哈希（同一次导出的产物恒相同）
     * @param tables     强类型表入口
     */
    public record LoadedConfig(String snapshotId, Tables tables) {

        public LoadedConfig {
            if (snapshotId == null || snapshotId.isBlank()) {
                throw new IllegalArgumentException("snapshotId 不能为空");
            }
            if (tables == null) {
                throw new IllegalArgumentException("tables 不能为空");
            }
        }
    }

    /**
     * 装载产物目录。
     *
     * @param dir 产物目录（含 manifest.jsonl 与各表 json）
     * @return 装载结果
     * @throws ConfigTableException 清单缺失、哈希不符、文件缺失、JSON 解析失败
     */
    public static LoadedConfig load(Path dir) {
        return load(dir, List.of());
    }

    /**
     * 装载产物目录，并要求清单里包含指定的表。
     *
     * @param dir            产物目录
     * @param requiredTables 本进程必须有的表（逻辑名，例如 currency）；缺失即失败
     */
    public static LoadedConfig load(Path dir, Collection<String> requiredTables) {
        if (dir == null) {
            throw new IllegalArgumentException("产物目录不能为空");
        }
        List<ConfigManifest.Entry> entries = ConfigManifest.verify(dir, requiredTables);
        Map<String, ConfigManifest.Entry> byFile = new HashMap<>();
        for (ConfigManifest.Entry entry : entries) {
            byFile.put(entry.file(), entry);
        }

        Tables.IJsonLoader loader = name -> resolve(dir, byFile, name);
        try {
            Tables tables = new Tables(loader);
            return new LoadedConfig(ConfigManifest.snapshotId(dir), tables);
        } catch (IOException e) {
            throw new ConfigTableException("装载配置产物失败：" + dir, e);
        }
    }

    /**
     * 把生成的装载器交来的「文件名（不含扩展名）」解析成 JSON。
     *
     * <p>生成代码调用的是 {@code loader.load("item_tbcurrency")}，不带扩展名，
     * 所以这里补 {@code .json} 再回清单里找。清单里没有 = 这份产物比代码旧，
     * 必须失败而不是回落到「空表」。
     */
    private static JsonElement resolve(Path dir, Map<String, ConfigManifest.Entry> byFile, String name)
            throws IOException {
        String fileName = name.endsWith(".json") ? name : name + ".json";
        ConfigManifest.Entry entry = byFile.get(fileName);
        if (entry == null) {
            throw new IOException("产物清单里没有「" + fileName
                    + "」：生成代码与产物不是同一次导出，请重新导出配置");
        }
        Path file = dir.resolve(fileName);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new IOException("读不了产物文件：" + file, e);
        }
        String actual = ConfigManifest.sha256Hex(bytes);
        if (!actual.equals(entry.sha256())) {
            throw new IOException("产物文件「" + fileName + "」在校验后被改动：清单 "
                    + entry.sha256() + "，实际 " + actual);
        }
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
    }
}
