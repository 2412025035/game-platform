package com.zyd.game.sql.console;

import java.util.List;

/**
 * <b>一次「点执行」的完整结果</b>：本次输入的 SQL 被切成多条语句后的逐条结果。
 *
 * <h2>失败语义</h2>
 * 一条语句失败后，同批<b>剩余语句不再执行</b>（{@link #failedIndex()} 指出是哪一条）。
 * 这与「继续执行后面的语句」相比更安全：前一条建表失败、后一条往它插数据，继续跑只会
 * 制造第二层错误，把真正的原因埋掉。
 *
 * <p>{@link #resultId()} 是本次结果在内存里的编号（只保留最近 20 次），导出 CSV 时用它取回
 * 完整结果；它不代表任何持久化身份。
 *
 * <p><b>并发</b>：不可变值对象；{@code rows} 里的单元格在构造时已复制为字符串。
 */
public record ExecutionReport(
        String resultId,
        String profileId,
        String profileName,
        String database,
        long at,
        long elapsedMs,
        List<StatementResult> statements,
        int failedIndex,
        String error) {

    /** 全部语句成功时返回 {@code true}。 */
    public boolean ok() {
        return error == null;
    }
}
