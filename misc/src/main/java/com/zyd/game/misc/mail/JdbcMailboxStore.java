package com.zyd.game.misc.mail;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.WriteMode;
import com.zyd.game.misc.storage.WriteModeGuard;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link MailboxStore} 的 MySQL 实现（表结构见 {@code game-platform/db/schema/20-user_z.schema.sql}）。
 *
 * <h2>三处条件 UPDATE 是全类的重点</h2>
 * <ul>
 *   <li>{@link #claim}：{@code WHERE ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?}
 *       —— 返回 1 才轮到调用方发物品；返回 0 说明别人先领了 / 已撤回 / 已过期；</li>
 *   <li>{@link #withdraw}：{@code WHERE ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL}
 *       —— 已领取的邮件不能撤回（撤回已领取等于扣款，那是另一条命令）；</li>
 *   <li>{@link #markRead}：{@code WHERE ReadAtMs IS NULL AND WithdrawnAtMs IS NULL}
 *       —— 只记<b>首次</b>已读；已读的再标一次返回 1（幂等），时间不变。</li>
 * </ul>
 * 判据一律用 {@code affectedRows}，不使用「先 SELECT 再 UPDATE」：后者在并发下
 * 两个请求都会通过检查，各自认为成功（重复发放/重复撤回）。
 *
 * <p><b>没有显式事务</b>：每条命令都是单语句，符合游戏服约定（见
 * {@code .github/copilot-instructions.md} §八）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcMailboxStore implements MailboxStore {

    /**
     * {@link #listVisible} 的默认条数（与邮箱上限同量级，避免一次把整箱拉出来）。
     */
    static final int DEFAULT_LIMIT = 100;

    private static final String SQL_INSERT =
            "INSERT INTO user_mail(MailId, UserId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs, ClaimCommandId) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /**
     * 幂等投递的普通 INSERT。MailId 已由 {@link MailIds} 持久分配，不能再用 MAX+1。
     *
     * <p><b>为什么不用 {@code ON DUPLICATE KEY UPDATE} 吞重复键</b>：这里有两类重复键 ——
     * {@code Uk_User_SourceCmd}（幂等命中）与 {@code (UserId, MailId)}（发号器缺陷/旧写入端）。
     * 用 upsert 吞掉会把后者静默记成「已投递」，那封邮件就丢了。
     * 正确做法是普通 INSERT + 异常后按幂等键复查（见 {@code deliverIfAbsent}）。
     */
    private static final String SQL_INSERT_BY_SOURCE =
            "INSERT INTO user_mail(UserId, MailId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs, SourceCommandId, ClaimCommandId)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_MAIL_ID_BY_SOURCE =
            "SELECT MailId FROM user_mail WHERE UserId = ? AND SourceCommandId = ?";

    private static final String SQL_FIND_BY_SOURCE =
            "SELECT " + MailRows.COLUMNS + " FROM user_mail WHERE UserId = ? AND SourceCommandId = ?";

    private static final String SQL_LIST_VISIBLE =
            "SELECT " + MailRows.COLUMNS
                    + " FROM user_mail"
                    + " WHERE UserId = ? AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?"
                    + " ORDER BY CreatedAtMs DESC, MailId DESC LIMIT ?";

    private static final String SQL_COUNT_UNCLAIMED =
            "SELECT COUNT(*) AS Cnt FROM user_mail"
                    + " WHERE UserId = ? AND ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL"
                    + " AND ExpireAtMs > ?";

    private static final String SQL_FIND_FOR_USER =
            "SELECT " + MailRows.COLUMNS + " FROM user_mail WHERE MailId = ? AND UserId = ?";

    private static final String SQL_MARK_READ =
            "UPDATE user_mail SET ReadAtMs = ?"
                    + " WHERE MailId = ? AND UserId = ? AND ReadAtMs IS NULL AND WithdrawnAtMs IS NULL";

    private static final String SQL_CLAIM =
            "UPDATE user_mail SET ClaimedAtMs = ?, ClaimCommandId = COALESCE(ClaimCommandId, ?)"
                    + " WHERE MailId = ? AND UserId = ? AND ClaimedAtMs IS NULL"
                    + " AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?";

    private static final String SQL_WITHDRAW_FOR_USER =
            "UPDATE user_mail SET WithdrawnAtMs = ?"
                    + " WHERE MailId = ? AND UserId = ? AND ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL";

    private final SqlExecutor jdbc;

    /**
     * @param jdbc 该分片的数据层（{@link Jdbc} 是它的实现之一；分片模式下由
     *             {@code ShardedMailboxStore} 传 {@code DbManager} 适配出的 {@link SqlExecutor}）
     */
    public JdbcMailboxStore(SqlExecutor jdbc) {
        // 构造期自检：这张表登记为「立即写」，任何把它接进快照/日志缓存的用法都会在这里炸。
        PlatformWriteModes.ensureRegistered();
        WriteModeGuard.require("user_mail", WriteMode.IMMEDIATE);
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null（连接由组合根给，本模块不建池）");
    }

    /** GM 的绝对过期时间参与比较；跨服默认有效期重试时会重新计算，不比较该值。 */
    private static boolean includeExpiryInIntent(String sourceCommandId) {
        return sourceCommandId.startsWith("gm:");
    }

    private static void assertSameIntent(String sourceCommandId, Mail existing, MailDraft retry,
                                         boolean compareExpiry) {
        long existingExpiry = compareExpiry ? existing.expireAtMs() : 0L;
        long retryExpiry = compareExpiry ? retry.expireAtMs() : 0L;
        String before = MailDigest.withoutCreatedAt(existing.userId(), existing.type(), existing.title(),
                existing.body(), existing.attachments(), existing.operator(), existing.reason(),
                existingExpiry);
        String after = MailDigest.withoutCreatedAt(retry.userId(), retry.type(), retry.title(), retry.body(),
                retry.attachments(), retry.operator(), retry.reason(), retryExpiry);
        if (!before.equals(after)) {
            throw new MailDeliveryConflictException("sourceCommandId 已用于另一封内容不同的邮件："
                    + sourceCommandId + "（userId=" + retry.userId() + "）");
        }
    }

    @Override
    public void insert(Mail mail) {
        Objects.requireNonNull(mail, "mail 不能为 null");
        // 显式写 MailId：不用自增（自增会强迫「插入后立刻回读 id」，那条写入就没法批量刷库）。
        // 不接住 insertAndReturnId 的返回值 —— 这里根本不需要它。
        jdbc.update(SQL_INSERT, mail.mailId(), mail.userId(), mail.type().name(), mail.title(),
                mail.body(), MailAttachments.format(mail.attachments()), mail.operator(),
                mail.reason(), mail.createdAtMs(), mail.expireAtMs(), mail.claimCommandId());
    }

    @Override
    public Optional<Long> deliverIfAbsent(String sourceCommandId, MailDraft draft) {
        Objects.requireNonNull(draft, "draft 不能为 null");
        if (sourceCommandId == null || sourceCommandId.isBlank()) {
            throw new IllegalArgumentException("sourceCommandId 不能为空：幂等投递必须能判重");
        }
        Optional<Mail> existing = findBySource(draft.userId(), sourceCommandId);
        if (existing.isPresent()) {
            assertSameIntent(sourceCommandId, existing.get(), draft,
                    includeExpiryInIntent(sourceCommandId));
            return Optional.empty();
        }
        long mailId = MailIds.next(jdbc, draft.userId());
        String claimCommandId = MailIds.legacyClaimCommandId(draft.userId(), mailId);
        try {
            jdbc.update(SQL_INSERT_BY_SOURCE,
                    draft.userId(), mailId, draft.type().name(), draft.title(), draft.body(),
                    MailAttachments.format(draft.attachments()), draft.operator(), draft.reason(),
                    draft.createdAtMs(), draft.expireAtMs(), sourceCommandId, claimCommandId);
        } catch (RuntimeException e) {
            // 重复键有两类：并发同键（幂等命中）与 MAX+1 抢号（调用方该重试）。
            // 复查幂等键才能区分；吞掉后者会让那封邮件静默丢失。
            Optional<Mail> raced = findBySource(draft.userId(), sourceCommandId);
            if (raced.isPresent()) {
                assertSameIntent(sourceCommandId, raced.get(), draft,
                        includeExpiryInIntent(sourceCommandId));
                return Optional.empty();
            }
            throw e;
        }
        java.util.OptionalLong insertedMailId = jdbc.queryLong(SQL_MAIL_ID_BY_SOURCE,
                draft.userId(), sourceCommandId);
        return insertedMailId.isPresent() ? Optional.of(insertedMailId.getAsLong()) : Optional.empty();
    }

    private Optional<Mail> findBySource(long userId, String sourceCommandId) {
        return jdbc.queryOne(SQL_FIND_BY_SOURCE, MailRows::map, userId, sourceCommandId);
    }

    @Override
    public List<Mail> listVisible(long userId, long nowMs, int limit) {
        int effectiveLimit = limit <= 0 ? DEFAULT_LIMIT : limit;
        return jdbc.query(SQL_LIST_VISIBLE, MailRows::map, userId, nowMs, effectiveLimit);
    }

    @Override
    public int countUnclaimed(long userId, long nowMs) {
        List<Integer> counts = jdbc.query(SQL_COUNT_UNCLAIMED, rs -> rs.getInt("Cnt"), userId, nowMs);
        return counts.isEmpty() ? 0 : counts.get(0);
    }

    @Override
    @Deprecated
    public Optional<Mail> find(long mailId) {
        // MailId 只在用户内唯一（主键 (UserId, MailId)）：单参数版本会返回「任意一个用户」的同号邮件。
        // 与其给出一个可能张冠李戴的结果，不如响亮失败 —— 这正是 ShardedMailboxStore 的做法。
        throw new UnsupportedOperationException(
                "<JdbcMailboxStore> MailId 只在用户内唯一，find(long mailId) 无法确定是哪个人；"
                        + "改用 find(userId, mailId)。mailId=" + mailId);
    }

    @Override
    public Optional<Mail> find(long userId, long mailId) {
        return jdbc.queryOne(SQL_FIND_FOR_USER, MailRows::map, mailId, userId);
    }

    @Override
    public boolean markRead(long mailId, long userId, long nowMs) {
        int affected = jdbc.update(SQL_MARK_READ, nowMs, mailId, userId);
        if (affected > 0) {
            return true;
        }
        // 已读过的再标一次也算成功（幂等）：判据是「这封邮件此刻归这个用户且未被撤回」。
        // 用带 userId 的重载：本类在分片模式下也可能被一个只覆盖某一片的实例持有，
        // 不带 userId 的查询会读到别的库里的同名 id（单库时两者等价）。
        return find(userId, mailId)
                .filter(mail -> mail.userId() == userId && !mail.withdrawn())
                .isPresent();
    }

    @Override
    public boolean claim(long mailId, long userId, long nowMs) {
        return claim(MailIds.legacyClaimCommandId(userId, mailId), mailId, userId, nowMs);
    }

    @Override
    public boolean claim(Mail mail, long nowMs) {
        Objects.requireNonNull(mail, "mail");
        return claim(mail.claimCommandId(), mail.mailId(), mail.userId(), nowMs);
    }

    private boolean claim(String claimCommandId, long mailId, long userId, long nowMs) {
        // 条件 UPDATE 决定成败：affectedRows=1 才是「本次抢到」。
        // COALESCE 只补旧行的空命令身份，绝不覆盖插入时持久化的值。
        int affected = jdbc.update(SQL_CLAIM, nowMs, claimCommandId, mailId, userId, nowMs);
        return affected > 0;
    }

    @Override
    @Deprecated
    public boolean withdraw(long mailId, long nowMs) {
        throw new UnsupportedOperationException(
                "<JdbcMailboxStore> MailId 只在用户内唯一，withdraw(long mailId, long nowMs) 无法确定是哪个人；"
                        + "改用 withdraw(userId, mailId, nowMs)。mailId=" + mailId);
    }

    @Override
    public boolean withdraw(long userId, long mailId, long nowMs) {
        return jdbc.update(SQL_WITHDRAW_FOR_USER, nowMs, mailId, userId) > 0;
    }
}
