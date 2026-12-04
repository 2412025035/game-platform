package com.zyd.game.gameserver.ops.mail;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.zyd.game.misc.mail.outbox.MailOutboxStore;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * <b>投递算法</b>：把 outbox 的 PENDING 行落到玩家分片，并把撤回同步回去。
 *
 * <h2>为什么规则写在这里，而不是散在 SQL 里</h2>
 * 「先判过期、再插入、插入已存在算成功、投递成功后再按上限懒删除、SQL 失败保持 PENDING」
 * 是投递的全部业务判断。写进 SQL 只能靠「看语句猜意图」，而写在这里就能用替身仓储
 * 逐条钉住（见 {@code MailOutboxDelivererTest}），不连库也能证明规则没变。
 *
 * <h2>邮箱上限：懒删除，不拒收</h2>
 * 每人最多 {@code mailboxLimit} 封（默认 500）。超了不是「拒收新邮件」，而是
 * <b>投递成功后删最早的「可删」邮件</b>：可删 = 附件已领取，或压根没有附件。
 * <b>未领取的附件邮件一封都不删</b> —— 删了等于吞掉玩家还没拿到的东西；
 * 所以「全是未领取附件邮件」时总数超过上限也照旧保存。
 * 先投递再删（不是先删再投）：先删会让「插入失败」变成白删老邮件。
 *
 * <h2>两种失败的区分（决定重试还是放弃）</h2>
 * <ul>
 *   <li><b>永久失败</b>（{@code markFailed}）：投递前已过期、{@code userId} 解不出区号。
 *       这两件事重试一万次也不会变 —— 留在 PENDING 只会每轮空转；</li>
 *   <li><b>可重试</b>（{@code recordAttempt}）：连不上分片、资源库缺配置、SQL 报错
 *       （含两个投递器并发抢到同一个 {@code MailId} 的重复键）。这些都能靠重跑修好，
 *       所以保持 PENDING，下一轮再试。</li>
 * </ul>
 *
 * <h2>dry-run</h2>
 * {@code apply=false} 时<b>一条写语句都不发</b>：只做路由与计数（总数 / 可删数），
 * 把「本该发生什么」逐封打出来。判据是「dry-run 之后 outbox 的 AttemptCount / DeliveryStatus
 * 一个字节都没变，分片里的邮件一行都没少」。
 *
 * <p><b>并发</b>：单线程使用（本类持有可变的计数，不是线程安全的）。
 */
final class MailOutboxDeliverer {

    /** {@code LastError} 是 {@code VARCHAR(512)}；超长会让整条 UPDATE 失败，错误本身被吞掉。 */
    private static final int MAX_ERROR_CHARS = 512;

    private final MailOutboxStore outbox;
    private final MailShardGateway shards;
    private final int mailboxLimit;
    private final boolean apply;

    /**
     * @param outbox        GM 库的 outbox 仓储
     * @param shards        玩家分片网关
     * @param mailboxLimit  每人邮件总数上限；投递成功后删到不超上限（只删附件已领取 / 无附件）
     * @param apply         {@code true} 真正写库；{@code false} 只报告
     */
    MailOutboxDeliverer(MailOutboxStore outbox, MailShardGateway shards, int mailboxLimit, boolean apply) {
        this.outbox = Objects.requireNonNull(outbox, "outbox 不能为 null");
        this.shards = Objects.requireNonNull(shards, "shards 不能为 null");
        if (mailboxLimit < 1) {
            throw new IllegalArgumentException("mailboxLimit 必须 >= 1：" + mailboxLimit);
        }
        this.mailboxLimit = mailboxLimit;
        this.apply = apply;
    }

    /**
     * 投递一轮。
     *
     * @param nowMs 当前时刻（判定过期；由调用方给，便于用 {@code --now-ms} 复现）
     * @param limit 本轮最多处理多少封
     */
    DeliverReport deliver(long nowMs, int limit) {
        List<OutboxMail> pending = outbox.pending(limit);
        int delivered = 0;
        int alreadyPresent = 0;
        int failed = 0;
        int retryable = 0;
        List<Outcome> outcomes = new ArrayList<>(pending.size());

        for (OutboxMail row : pending) {
            MailRoute route;
            try {
                route = shards.routeOf(row.userId());
            } catch (UnroutableUserException e) {
                failed++;
                outcomes.add(fail(row, -1, "-", "FAILED_UNROUTABLE", e.getMessage()));
                continue;
            } catch (RuntimeException e) {
                retryable++;
                outcomes.add(retry(row, null, "RETRY", e));
                continue;
            }

            if (row.expiredAt(nowMs)) {
                failed++;
                outcomes.add(fail(row, route.originZoneId(), route.alias(), "FAILED_EXPIRED",
                        "投递前已过期：ExpireAtMs=" + row.expireAtMs() + " <= now=" + nowMs));
                continue;
            }

            try {
                if (!apply) {
                    long total = shards.countMails(row.userId());
                    long deletable = shards.countDeletable(row.userId());
                    long wouldPrune = Math.min(deletable, Math.max(0, total + 1 - mailboxLimit));
                    outcomes.add(new Outcome(row.outboxId(), row.userId(), route.originZoneId(),
                            route.alias(), "WOULD_DELIVER",
                            "当前 " + total + " 封（上限 " + mailboxLimit + "，将删最早的 "
                                    + wouldPrune + " 封可删邮件）"));
                    continue;
                }
                if (shards.insertFromOutbox(row)) {
                    delivered++;
                } else {
                    // 上一次投递已经写进分片、只是没来得及标 outbox —— 幂等视为成功。
                    alreadyPresent++;
                }
                outbox.markDelivered(row.outboxId(), nowMs);
            } catch (RuntimeException e) {
                retryable++;
                outcomes.add(retry(row, route, "RETRY", e));
                continue;
            }
            // 懒删除放在投递成功之后：先删会让「插入失败」变成白删老邮件。
            // 腾地方失败不算这一行失败（邮件已经投出去了），下一封到达时会再试。
            outcomes.add(new Outcome(row.outboxId(), row.userId(), route.originZoneId(),
                    route.alias(), "DELIVERED", pruneAfterDelivery(row)));
        }
        return new DeliverReport(pending.size(), delivered, alreadyPresent, failed, retryable, outcomes);
    }

    /**
     * 投递成功后的懒删除：删最早的「附件已领取 / 无附件」邮件，直到总数回到上限内。
     *
     * <p>失败只写进报告，不改变这一行的结论 —— 邮件已经投出去了，把已经成功的一行标成
     * 「待重试」会让调度器反复重跑同一批，而真正要重试的只是下一次腾地方。
     */
    private String pruneAfterDelivery(OutboxMail row) {
        try {
            int pruned = shards.pruneToLimit(row.userId(), mailboxLimit, row.outboxId());
            return pruned > 0
                    ? "；按上限删了最早的 " + pruned + " 封（仅限附件已领取 / 无附件）"
                    : "";
        } catch (RuntimeException e) {
            return "；投递成功但腾地方失败（下一封到达时会再试）：" + describe(e);
        }
    }

    /**
     * 撤回同步一轮：outbox 里「已投递且已撤回」的行，把撤回补到玩家分片。
     *
     * <p>这类行只在一种竞态下出现：投递器读到了 PENDING 行，GM 同时撤回（仍是 PENDING），
     * 投递器随后插入并 {@code markDelivered} —— 于是 outbox 是 DELIVERED + WithdrawnAtMs。
     * 不补这一步，玩家会在游戏里看到一封 GM 认为已经撤回的邮件。
     */
    WithdrawReport syncWithdrawals(long nowMs, int limit) {
        List<OutboxMail> rows = outbox.deliveredAndWithdrawn(limit);
        int withdrawn = 0;
        int alreadyClaimed = 0;
        int failed = 0;
        List<Outcome> outcomes = new ArrayList<>(rows.size());

        for (OutboxMail row : rows) {
            long withdrawnAtMs = row.withdrawnAtMs() == null ? nowMs : row.withdrawnAtMs();
            MailRoute route = null;
            try {
                route = shards.routeOf(row.userId());
                boolean changed = shards.withdrawByOutbox(row.userId(), row.outboxId(), withdrawnAtMs);
                if (!apply) {
                    outcomes.add(new Outcome(row.outboxId(), row.userId(), route.originZoneId(),
                            route.alias(), changed ? "WOULD_WITHDRAW" : "WOULD_SKIP_WITHDRAW",
                            changed ? "" : "玩家已领取 / 已撤回 / 行不存在"));
                    continue;
                }
                outbox.markWithdrawn(row.outboxId(), nowMs);
                if (changed) {
                    withdrawn++;
                } else {
                    alreadyClaimed++;
                }
                outcomes.add(new Outcome(row.outboxId(), row.userId(), route.originZoneId(),
                        route.alias(), changed ? "WITHDRAWN" : "WITHDRAWN_ALREADY_CLAIMED",
                        changed ? "" : "玩家已领取 / 已撤回 / 行不存在"));
            } catch (RuntimeException e) {
                // 这一行是 DELIVERED 而不是 PENDING：recordAttempt 的条件 UPDATE 不会命中，
                // 调它等于什么都没记。所以失败只进报告，行留在原状态等下一轮（下一轮的查询
                // 仍然会选中它：条件是「已投递且已撤回」，与尝试次数无关）。
                failed++;
                outcomes.add(new Outcome(row.outboxId(), row.userId(),
                        route == null ? -1 : route.originZoneId(),
                        route == null ? "-" : route.alias(),
                        apply ? "WITHDRAW_RETRY" : "WOULD_WITHDRAW_RETRY", describe(e)));
            }
        }
        return new WithdrawReport(rows.size(), withdrawn, alreadyClaimed, failed, outcomes);
    }

    // ------------------------------------------------------------------ 内部

    private Outcome fail(OutboxMail row, int originZoneId, String alias, String action, String detail) {
        if (apply) {
            outbox.markFailed(row.outboxId(), truncate(detail));
            return new Outcome(row.outboxId(), row.userId(), originZoneId, alias, action, detail);
        }
        return new Outcome(row.outboxId(), row.userId(), originZoneId, alias, "WOULD_" + action, detail);
    }

    private Outcome retry(OutboxMail row, MailRoute route, String action, RuntimeException failure) {
        String detail = describe(failure);
        if (apply) {
            outbox.recordAttempt(row.outboxId(), truncate(detail));
        }
        return new Outcome(row.outboxId(), row.userId(),
                route == null ? -1 : route.originZoneId(),
                route == null ? "-" : route.alias(),
                apply ? action : "WOULD_" + action, detail);
    }

    private static String describe(RuntimeException failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : "：" + message);
    }

    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= MAX_ERROR_CHARS ? text : text.substring(0, MAX_ERROR_CHARS);
    }

    /** 一封邮件的处理结论（报告出口逐行打印它）。 */
    record Outcome(long outboxId, long userId, int originZoneId, String target, String action, String detail) {
    }

    /**
     * 投递一轮的汇总。
     *
     * @param scanned        本轮从 outbox 取出的 PENDING 行数
     * @param delivered      本次真正插入分片的行数
     * @param alreadyPresent 分片里已存在（幂等命中）的行数
     * @param failed         判为永久失败的行数（已过期 / 邮箱满 / id 解不出区号）
     * @param retryable      判为可重试、保持 PENDING 的行数
     */
    record DeliverReport(int scanned, int delivered, int alreadyPresent, int failed, int retryable,
                         List<Outcome> outcomes) {
    }

    /**
     * 撤回同步一轮的汇总。
     *
     * @param scanned        本轮取出的「已投递且已撤回」行数
     * @param withdrawn      分片上真的改到了的行数
     * @param alreadyClaimed 分片上已领取 / 已撤回 / 不存在（撤回无意义）的行数
     * @param failed         同步失败、留待下一轮的行数
     */
    record WithdrawReport(int scanned, int withdrawn, int alreadyClaimed, int failed,
                          List<Outcome> outcomes) {
    }
}
