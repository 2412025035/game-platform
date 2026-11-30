package com.zyd.game.misc.config.jsonl;

import com.zyd.game.config.schema.ConfigProblem;

import java.util.List;

/**
 * <b>配置加载失败</b>：带着<b>全部</b>问题一起抛。
 *
 * <p><b>为什么不在第一条就停</b>：一份产物可能有十几处问题（手改过的文件尤其如此）。
 * 只报第一条会让人来回改十几轮，而每次都要重启一次进程。
 *
 * <p><b>为什么是 RuntimeException</b>：加载发生在启动路径上，组合根不会去 catch 每一种
 * 检查失败；抛受检异常只会让每个调用点写一个无意义的 throws。失败语义是
 * 「<b>起不来</b>」，这与 {@code ItemCatalogFile} 现有口径一致。
 *
 * <p><b>并发</b>：不可变。
 */
public final class ConfigLoadException extends RuntimeException {

    private final transient List<ConfigProblem> problems;

    /**
     * @param message  一行摘要（表名 + 问题数 + 第一条）
     * @param problems 全部问题（已排序）
     */
    public ConfigLoadException(String message, List<ConfigProblem> problems) {
        super(message);
        this.problems = List.copyOf(problems);
    }

    /** 全部问题。 */
    public List<ConfigProblem> problems() {
        return problems;
    }
}
