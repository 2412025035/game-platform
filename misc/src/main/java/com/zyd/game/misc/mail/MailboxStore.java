package com.zyd.game.misc.mail;

import java.util.List;
import java.util.Optional;

/**
 * <b>邮箱仓储（端口）</b>：写邮件、列邮件、标已读、领取、撤回。
 *
 * <h2>为什么写（GM）与读（玩家）共用同一个端口</h2>
 * 两侧读写的是同一张 {@code user_mail}、同一套状态判据（未过期 / 未领取 / 未撤回）。
 * 拆成两个接口会让「能不能领」在两处各写一遍，而那种漂移的表现是
 * <b>界面显示能领、点下去报错</b>（或者反过来，明明能领却灰着）。
 * 访问控制的边界在<b>进程</b>上（GM 进程只有写与查询，游戏服才有领取路径），
 * 不在接口上 —— 用编译期接口去挡运行期同库访问，挡不住，只会让人误以为挡住了。
 *
 * <h2>状态迁移只能通过这里</h2>
 * {@link #markRead} / {@link #claim} / {@link #withdraw} 都返回 {@code boolean}：
 * {@code false} 表示<b>条件不满足</b>（已领过、已撤回、已过期），不是异常。
 * 调用方必须把 {@code false} 当成正常结果处理（并发重复领取、过期后领取都会走到这里）。
 *
 * <h2>分片契约（实现方与调用方都要遵守）</h2>
 * <ul>
 *   <li><b>{@code userId} 是分片键</b>：生产部署按收件人落 {@code user_z<originZoneId>}，
 *       不同用户可能在不同物理库；</li>
 *   <li><b>禁止不带 {@code userId} 的方法</b>：那种方法只能广播扫全库。旧签名保留为
 *       {@code @Deprecated} 并由分片实现直接抛 {@link UnsupportedOperationException}；</li>
 *   <li><b>排障</b>：分片实现（游戏服的 {@code ShardedMailboxStore}）会给每条 SQL 打上目标标记，
 *       DEBUG 日志形如 {@code <shard user_z7.user_mail> update INSERT ...}；
 *       需要主动问时用它的 {@code targetOf(long)}。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须线程安全；状态迁移必须用条件 UPDATE 闭合
 * （「先查再改」在并发下会让两方都认为自己成功）。
 */
public interface MailboxStore {

    /**
     * 写一封邮件（{@code MailId} 是「该用户邮箱内的序号」，不是全局 id）。
     *
     * <p><b>正常投递不走这里</b>：投递器在 SQL 里按用户 {@code MAX(MailId)+1} 分配，
     * 并把 {@code OutboxId} 一起写进去（幂等键）。本方法服务测试与「已知序号」的特殊路径。
     *
     * @param mail 已带 {@code (userId, mailId)} 的邮件（{@link MailDraft#withId(long)} 生成）
     * @throws IllegalArgumentException id 已存在（同用户同 id 重复插入是调用方 bug，不该静默覆盖）
     */
    void insert(Mail mail);

    /**
     * <b>幂等投递</b>：按 {@code (userId, sourceCommandId)} 去重后插入，并在同一条 SQL 里分配该用户的
     * {@code MailId}（{@code MAX+1}）。
     *
     * <p><b>为什么必须由存储做去重</b>：跨服 → 游戏服的投递没有共享事务，重试与断线重连都可能让同一封
     * 邮件到达两次。只在调用方内存里按 {@code commandId} 去重，进程重启后记录消失 → 带附件的邮件重复发奖。
     * 唯一键 {@code Uk_User_SourceCmd(UserId, SourceCommandId)} 让第二封在数据库层插不进去。
     *
     * <p><b>为什么返回 {@code MailId}</b>：领取命令身份是 {@code mail:<userId>:<mailId>}，
     * 调用方（投递方）需要它来做结果回执与事后对账。
     *
     * @param sourceCommandId 幂等键（非空；同一用户下唯一）
     * @param draft           邮件草稿（无需自带 id：序号由本方法分配）
     * @return 新邮件的 {@code MailId}；该 {@code (userId, sourceCommandId)} 已存在时返回空（不重复投递）
     */
    java.util.Optional<Long> deliverIfAbsent(String sourceCommandId, MailDraft draft);

    /**
     * 玩家可见的邮件（<b>未撤回、未过期</b>），按发送时刻倒序。
     *
     * <p>已领取的<b>仍然显示</b>（玩家要能看到自己领过什么），过期与撤回的不显示。
     *
     * @param userId 收件人
     * @param nowMs  当前时刻（判定过期）
     * @param limit  最多返回几封（{@code <=0} 表示用默认值）
     */
    List<Mail> listVisible(long userId, long nowMs, int limit);

    /**
     * 未领取且未过期的邮件数（邮箱上限用）。
     *
     * <p><b>这是体验保护而不是安全边界</b>：MySQL 5.7 无法用部分索引表达
     * 「只统计未领取」，并发发送时允许轻微超出上限。
     */
    int countUnclaimed(long userId, long nowMs);

    /**
     * 按身份查一封（<b>已废弃</b>）。
     *
     * @deprecated {@code MailId} 只在用户内唯一（主键 {@code (UserId, MailId)}），
     *             单参数版本无法确定是哪个人 —— 所有实现都直接抛
     *             {@link UnsupportedOperationException}。用 {@link #find(long, long)}。
     */
    @Deprecated
    Optional<Mail> find(long mailId);

    /**
     * 按 {@code (userId, mailId)} 查一封。
     *
     * <p><b>为什么必须带 {@code userId}</b>：邮件按收件人分片（{@code user_z<originZoneId>}）。
     * 只给 {@code mailId} 时，分片实现只能扫全部库，而扫描本身就把「查询」变成了全服操作。
     *
     * @return 邮件；不存在或不属于该用户时为空
     */
    Optional<Mail> find(long userId, long mailId);

    /**
     * 标记已读（幂等：已读过再标一次返回 {@code true} 且不改时间）。
     *
     * @return {@code false} 表示邮件不存在、不属于该用户、或已撤回
     */
    boolean markRead(long mailId, long userId, long nowMs);

    /**
     * 领取：条件 UPDATE（未领取 + 未撤回 + 未过期）。
     *
     * <p><b>为什么必须是条件 UPDATE</b>：并发的两次领取都要先判断「能不能领」，
     * 若判断与写入分开，两方都会通过判断、各加一次物品。
     * 条件 UPDATE 让数据库串行化这一步，成功的那一方才去发物品。
     *
     * @return {@code true} = 本次领取抢到了（调用方可以发物品）；
     *         {@code false} = 已领过 / 已撤回 / 已过期 / 不存在
     */
    boolean claim(long mailId, long userId, long nowMs);

    /** 用已读出的邮件领取：保留数据库中的稳定 ClaimCommandId，旧行回退旧格式。 */
    default boolean claim(Mail mail, long nowMs) {
        return claim(mail.mailId(), mail.userId(), nowMs);
    }

    /**
     * 撤回（不带收件人，<b>已废弃</b>）。
     *
     * <p>类型层面的「能不能撤回」由 {@link MailType#withdrawable()} 判（GM 侧先查再调）。
     * 这里只管<b>状态</b>：已领取或已撤回的邮件返回 {@code false}。
     *
     * @deprecated {@code MailId} 只在用户内唯一，单参数版本无法确定是哪个人 ——
     *             所有实现都直接抛 {@link UnsupportedOperationException}。
     *             用 {@link #withdraw(long, long, long)}。
     */
    @Deprecated
    boolean withdraw(long mailId, long nowMs);

    /**
     * 撤回（带收件人，分片安全）：条件 UPDATE（未领取 + 未撤回 + <b>属于该用户</b>）。
     *
     * <p>多出的 {@code AND UserId = ?} 不是为了更严格，而是分片必需：同一个 {@code MailId}
     * 只在收件人所在的那个库里，路由错了会「撤回成功、但撤的是别的库里的同名 id」。
     *
     * @return {@code true} = 本次撤回了
     */
    boolean withdraw(long userId, long mailId, long nowMs);
}
