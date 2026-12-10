package com.zyd.game.misc.configparam.publish;

/**
 * <b>运营参数覆盖（{@code config_override}）的写入契约</b>：只给 GM 用。
 *
 * <p><b>为什么写侧单独一个包</b>：与 {@code warzone} / {@code warzone.publish} 同一个取舍 ——
 * 游戏服、跨服、战斗服只需要读，让它们在<b>编译期</b>就拿不到写覆盖的能力，
 * 比在代码评审里盯着「别调这个方法」可靠得多。GM 的组合根去 {@code requires} 这个包。
 *
 * <p><b>两个写者不越界</b>：本包只写 {@code config_override}（GM 的长期改动），
 * <b>不写</b> {@code config_param} 的 base（除非走 {@link ConfigParamBaseWriter} 那条显式的发布路径）。
 *
 * <p><b>覆盖没有到期时刻（2026-12-10 改）</b>：写进去就一直生效，直到有人<b>显式撤销</b>。
 * 到期自动失效被删掉的理由见 {@code ConfigParamOverride} 的类注释；代价是「忘了撤销」，
 * 所以每条覆盖都必须留下操作员、原因与写入时刻，GM 列表要显示已生效时长。
 *
 * <p><b>撤销不删行</b>：撤销 = 置 {@code IsActive = 0}。删行会让「谁在什么时候改过」无从回答，
 * 而覆盖表的行数是几十的量级，留着不构成负担。
 *
 * <p><b>并发</b>：实现必须线程安全。
 */
public interface ConfigParamOverrideWriter {

    /**
     * 写入一条覆盖；同一 {@code (环境, 表, 键)} 已有的生效覆盖会先被撤销。
     *
     * <p><b>为什么是「先撤销再插入」而不是 upsert</b>：覆盖表要保留历史（谁、为什么、何时），
     * 所以不能覆盖同一行。两步必须在<b>一个事务</b>里 —— 分开执行时，中间崩溃会留下
     * 「旧的已撤销、新的没写进去」，该键静默回到 base 值，而 GM 页面会显示「已保存」。
     *
     * @param env      环境
     * @param table    配置表逻辑名
     * @param key      参数键
     * @param value    覆盖值
     * @param operator 操作员（GM 账号）
     * @param reason   为什么改（工单号/说明），可为空串
     * @param nowMs    写入时刻（epoch 毫秒），写进 {@code CreatedAtMs}
     * @return 被撤销的旧覆盖条数（0 = 这个键之前没有生效覆盖）
     */
    int override(String env, String table, String key, String value,
                 String operator, String reason, long nowMs);

    /**
     * 撤销一条覆盖（置 {@code IsActive = 0}），行本身保留。
     *
     * @return 被撤销的行数（0 = 本来就没有生效覆盖，调用方应据此告诉使用者「没改到」）
     */
    int revoke(String env, String table, String key);
}