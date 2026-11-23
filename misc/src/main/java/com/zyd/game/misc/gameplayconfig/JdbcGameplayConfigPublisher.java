package com.zyd.game.misc.gameplayconfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.Tx;

/**
 * {@link GameplayConfigPublisher} 的 JDBC 实现：写 {@code platform_config} 库的两张表。
 *
 * <h2>一次发布做了什么（顺序不能换）</h2>
 * <ol>
 *   <li><b>先保证版本行存在</b>（单条自动提交语句，事务外）：不先建行，下面的
 *       {@code SELECT ... FOR UPDATE} 在首次发布时锁不到任何行，两个并发发布者会各自算出
 *       {@code version=1}，然后一个在插入内容时撞主键 —— 报错是「Duplicate entry」，
 *       看不出是并发问题。<b>这一步不能挪进事务</b>：事务里的 {@code INSERT} 先拿共享锁，
 *       两个发布者随后各自要把它升级成 {@code FOR UPDATE} 的排他锁，那是典型的死锁形状。</li>
 *   <li><b>锁住版本行并读当前版本</b>（{@code FOR UPDATE}）：版本号在这里分配，不靠 JVM 计数器
 *       （重启归零会让两份不同内容自称同一版本）。</li>
 *   <li><b>先判幂等</b>：摘要与当前版本相同就<b>直接返回，不写库、不涨版本号</b>。
 *       顺序写反了，「写库成功但应答丢失」的重试会把版本号一路涨上去，每次涨都让所有客户端白拉一遍。</li>
 *   <li><b>读旧内容算差异</b>（只有真要发布时才读）：差异要写进 {@code DiffSummary}，
 *       运维据此判断「我这次到底改了哪几条」。</li>
 *   <li><b>插内容 → 更新版本行</b>：两者在同一个事务里，所以库外看不到「版本已涨、内容还是旧的」。</li>
 * </ol>
 *
 * <h2>为什么这里可以开事务</h2>
 * 根 {@code copilot-instructions.md} §八禁止的是<b>游戏服</b>的显式事务（每条 SQL 的延迟都敏感）。
 * 本类属于受控发布角色：一次发布几条到几万条，原子性是硬要求 —— 半份内容配上新版本号，
 * 客户端会把「缺一半的配置」当成完整的最新版本缓存下来。连接由组合根注入，本类不建池。
 *
 * <h2>并发</h2>
 * 无状态（只持 {@link Jdbc}）；同族并发发布由行锁串行化，异族之间互不阻塞。
 */
public final class JdbcGameplayConfigPublisher implements GameplayConfigPublisher {

    private static final String ENSURE_VERSION_ROW =
            "INSERT INTO gameplay_config_version"
                    + " (Family, Version, Digest, RowCount, Operator, DiffSummary, PublishedAtMs)"
                    + " VALUES (?, 0, '', 0, '', '', 0)"
                    + " ON DUPLICATE KEY UPDATE Version = Version";

    private static final String SELECT_VERSION_FOR_UPDATE =
            "SELECT Version, Digest FROM gameplay_config_version WHERE Family = ? FOR UPDATE";

    private static final String SELECT_CONTENT =
            "SELECT ConfigKey, Value FROM gameplay_config WHERE Family = ? AND Version = ?";

    private static final String INSERT_CONTENT =
            "INSERT INTO gameplay_config (Family, Version, ConfigKey, Value) VALUES (?, ?, ?, ?)";

    private static final String UPSERT_VERSION =
            "INSERT INTO gameplay_config_version"
                    + " (Family, Version, Digest, RowCount, Operator, DiffSummary, PublishedAtMs)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE Version = VALUES(Version), Digest = VALUES(Digest),"
                    + " RowCount = VALUES(RowCount), Operator = VALUES(Operator),"
                    + " DiffSummary = VALUES(DiffSummary), PublishedAtMs = VALUES(PublishedAtMs)";

    private final Jdbc jdbc;

    public JdbcGameplayConfigPublisher(Jdbc jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public GameplayConfigPublishResult publish(String family, Map<String, String> entries,
                                               String operator, String note) {
        String normalizedFamily = requireFamily(family);
        Map<String, String> normalizedEntries = requireEntries(entries);
        String safeOperator = normalizeOperator(operator);
        String safeNote = normalizeNote(note);
        String digest = GameplayConfigDigest.of(normalizedEntries);
        int rowCount = normalizedEntries.size();

        // 先把版本行「保证存在」，再开事务锁它。这两步不能合进一个事务：
        // 事务里的 INSERT 会先拿共享锁，两个发布者随后各自升级成 FOR UPDATE 的排他锁 —— 那是典型的死锁形状。
        // 这一步是单条自动提交语句，锁在语句结束就释放。
        jdbc.update(ENSURE_VERSION_ROW, normalizedFamily);

        return jdbc.inTransaction(tx -> {
            CurrentVersion current = tx.queryOne(SELECT_VERSION_FOR_UPDATE,
                            resultSet -> new CurrentVersion(resultSet.getLong(1), resultSet.getString(2)),
                            normalizedFamily)
                    .orElseThrow(() -> new IllegalStateException(
                            "<JdbcGameplayConfigPublisher> 版本行刚保证过存在却读不到（Family=" + normalizedFamily
                                    + "）：检查 gameplay_config_version 的主键是否被人改过"));
            long previousVersion = current.version;
            if (previousVersion > 0 && digest.equals(current.digest)) {
                return new GameplayConfigPublishResult(normalizedFamily, previousVersion, previousVersion,
                        rowCount, GameplayConfigPublishResult.Outcome.UNCHANGED, GameplayConfigDiff.EMPTY, digest);
            }

            Map<String, String> before = previousVersion > 0
                    ? loadContent(tx, normalizedFamily, previousVersion)
                    : Map.of();
            GameplayConfigDiff diff = GameplayConfigDiff.between(before, normalizedEntries);
            long version = previousVersion + 1;

            List<Object[]> rows = new ArrayList<Object[]>(rowCount);
            for (Map.Entry<String, String> entry : normalizedEntries.entrySet()) {
                rows.add(new Object[] {normalizedFamily, version, entry.getKey(), entry.getValue()});
            }
            tx.batch(INSERT_CONTENT, rows);
            tx.update(UPSERT_VERSION, normalizedFamily, version, digest, rowCount, safeOperator,
                    summarize(diff, safeNote), System.currentTimeMillis());

            return new GameplayConfigPublishResult(normalizedFamily, previousVersion, version, rowCount,
                    GameplayConfigPublishResult.Outcome.PUBLISHED, diff, digest);
        });
    }

    private static Map<String, String> loadContent(Tx tx, String family, long version) {
        List<Map.Entry<String, String>> rows = tx.query(SELECT_CONTENT,
                resultSet -> Map.entry(resultSet.getString(1), resultSet.getString(2)),
                family, version);
        Map<String, String> content = new LinkedHashMap<String, String>(rows.size() * 2);
        for (Map.Entry<String, String> row : rows) {
            content.put(row.getKey(), row.getValue());
        }
        return content;
    }

    /** 差异摘要 + 人读说明，超长按列宽截断（截断比写库失败好：说明不是判据，版本号才是）。 */
    private static String summarize(GameplayConfigDiff diff, String note) {
        String diffText = diff.summary();
        String text;
        if (note.isEmpty()) {
            text = diffText;
        } else if (diffText.isEmpty()) {
            text = "note=" + note;
        } else {
            text = diffText + " note=" + note;
        }
        if (text.length() <= MAX_SUMMARY_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_SUMMARY_LENGTH - 1) + "…";
    }

    private static String requireFamily(String family) {
        if (family == null || family.isBlank()) {
            throw new IllegalArgumentException("配置族不能为空：客户端就是按族名比对版本的");
        }
        String trimmed = family.trim();
        if (trimmed.length() > MAX_FAMILY_LENGTH) {
            throw new IllegalArgumentException("配置族「" + trimmed + "」超过 " + MAX_FAMILY_LENGTH
                    + " 个字符（与 gameplay_config_version.Family 列同宽）");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                throw new IllegalArgumentException("配置族「" + trimmed + "」含空白字符："
                        + "族名会被拼进协议与日志，空白会被两端各自 trim 掉，从而出现「同一个族两个名字」");
            }
        }
        return trimmed;
    }

    /**
     * 校验并规整条目：按键升序（摘要与写入顺序都依赖它）、拒绝空值、拒绝超长键。
     *
     * <p><b>为什么空族一律拒绝</b>：发布空族等于把这一族的玩法配置清空，而它的表现是
     * 「线上玩法突然什么都不给」—— 那通常是发布脚本读错了文件，而不是有人真的要清空。
     * 真要清空请走运维流程（明确知道自己在删什么），不要让它成为一次「看起来成功的发布」。
     */
    private static Map<String, String> requireEntries(Map<String, String> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("内容为空：发布一个空族等于把玩法配置清空；"
                    + "如果确实要清空，请走运维流程而不是发一次「成功的发布」");
        }
        Map<String, String> normalized = new TreeMap<String, String>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("有条目的键为空：" + entries.size()
                        + " 条里至少一条没有键（客户端按键查内容，空键永远查不到）");
            }
            if (key.length() > MAX_KEY_LENGTH) {
                throw new IllegalArgumentException("键「" + key + "」超过 " + MAX_KEY_LENGTH
                        + " 个字符（与 gameplay_config.ConfigKey 列同宽）");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("键「" + key + "」的值为 null："
                        + "库里 Value 是 NOT NULL，空值请显式写空串（否则会被读成「这条不存在」）");
            }
            normalized.put(key, entry.getValue());
        }
        return normalized;
    }

    private static String normalizeOperator(String operator) {
        if (operator == null) {
            return "";
        }
        String trimmed = operator.trim();
        if (trimmed.length() > 64) {
            throw new IllegalArgumentException("operator 超过 64 个字符（与 gameplay_config_version.Operator 列同宽）："
                    + "长工单号请截到账号或短号，不要让它被静默截断");
        }
        return trimmed;
    }

    private static String normalizeNote(String note) {
        return note == null ? "" : note.trim();
    }

    /** 事务内读到的当前版本：版本号 + 摘要（摘要用于幂等判定）。 */
    private record CurrentVersion(long version, String digest) {
    }
}
