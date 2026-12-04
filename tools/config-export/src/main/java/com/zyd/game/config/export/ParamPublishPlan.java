package com.zyd.game.config.export;

import java.util.List;

/**
 * <b>一次运营参数导出的结果</b>：要执行的 SQL + 三档计数 + 遮蔽报告。
 *
 * <p><b>为什么 SQL 与计数放在同一个对象里</b>：报告与脚本必须来自同一次计算。
 * 分两次算（一次统计、一次生成）在「中途文件被改」时会给出互相矛盾的结论，
 * 而那种矛盾最难查 —— 两个数看起来都合理。
 *
 * <p><b>为什么没有「删除」计数</b>：base 只增改不删。一条键从表里消失时，库里那一行会留着
 * （值为上一次导出的结果）。真要下线一个键，是运维的显式动作，不是导出流程的副作用 ——
 * 让导出自动 DELETE，等于「Excel 少填一行就把线上参数删了」，而那种事故没有回滚路径。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param sql         要执行的 SQL（无变化时是空串，调用方据此决定不落盘）
 * @param inserted    新增的键数（库里原本没有）
 * @param updated     修改的键数（库里有、值变了）
 * @param unchanged   未变的键数（值相同，不写）
 * @param maskedLines 被 GM 覆盖遮蔽的键，一行一个（人读；无遮蔽时为空列表）
 */
public record ParamPublishPlan(
        String sql,
        int inserted,
        int updated,
        int unchanged,
        List<String> maskedLines) {

    public ParamPublishPlan {
        if (sql == null) {
            throw new IllegalArgumentException("sql 不能是 null（无变化时用空串）");
        }
        maskedLines = List.copyOf(maskedLines);
    }

    /** 本次是否有需要写库的变化。 */
    public boolean hasChanges() {
        return inserted + updated > 0;
    }
}
