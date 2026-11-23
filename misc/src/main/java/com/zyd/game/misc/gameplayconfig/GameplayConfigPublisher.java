package com.zyd.game.misc.gameplayconfig;

import java.util.Map;

/**
 * <b>写入侧</b>：发布一个配置族的新版本（整族换版）。
 *
 * <p><b>为什么整族换版而不是逐条改</b>：逐条改没有「一次发布」的边界 ——
 * 客户端拿到的版本号无法对应一份确定的完整内容（发布到一半时它既不是旧版也不是新版）。
 * 整族换版把「内容」与「版本」绑成一个原子事实，客户端只需要比版本号。
 *
 * <p><b>谁能调</b>：受控角色（运维 / GM / 离线批处理）。游戏服<b>不要</b>调它 ——
 * 它对每条语句都要事务与行锁，而游戏服对延迟敏感（见根 {@code copilot-instructions.md} §八）。
 *
 * <p><b>并发</b>：实现必须线程安全；同一族的并发发布由存储的 {@code SELECT ... FOR UPDATE}
 * 串行化（两个发布者拿到两个<b>不同</b>的版本号，不会重号）。
 */
public interface GameplayConfigPublisher {

    /**
     * 发布一个配置族的新版本。
     *
     * <p><b>幂等</b>：内容与当前版本完全相同时<b>不写库、不涨版本号</b>，
     * 返回 {@link GameplayConfigPublishResult.Outcome#UNCHANGED}。这条对重试很关键：
     * 「写库成功但应答丢了」的重试若涨了版本号，所有客户端都要白拉一遍内容。
     *
     * @param family  配置族（非空、不含空白、长度不超过 {@value #MAX_FAMILY_LENGTH}）
     * @param entries 整族的条目（键 → 值）；<b>不允许为空</b>（发布一个空族等于把玩法配置清空）
     * @param operator 谁改的（账号 / 工单号）；{@code null} 或空串表示不知道，会原样写空串
     * @param note     人读的补充说明（会拼在差异摘要后面）；{@code null} 视为空
     * @return 发布结果（新版本号、变化量、摘要）
     * @throws IllegalArgumentException 参数不合法（消息里指名是哪个键/哪个族）
     */
    GameplayConfigPublishResult publish(String family, Map<String, String> entries, String operator, String note);

    /** 配置族名的最大长度，与 {@code gameplay_config_version.Family}（{@code VARCHAR(64)}）一致。 */
    int MAX_FAMILY_LENGTH = 64;

    /** 单个键的最大长度，与 {@code gameplay_config.ConfigKey}（{@code VARCHAR(191)}）一致。 */
    int MAX_KEY_LENGTH = 191;

    /** 说明字段的最大长度，与 {@code gameplay_config_version.DiffSummary}（{@code VARCHAR(512)}）一致。 */
    int MAX_SUMMARY_LENGTH = 512;
}
