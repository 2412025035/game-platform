package com.zyd.game.gm.tablerefresh;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.jdbc.Jdbc;

/**
 * <b>把一份「导出后的表」整表替换进目标物理表</b>（一表一事务）。
 *
 * <h2>语义</h2>
 * 一个数据文件 = 一张表<b>现在应有的全部行</b>。所以执行是
 * {@code DELETE FROM <表>} + 批量 {@code INSERT}，在<b>同一个事务</b>里。
 * 不提供「按主键 upsert」：那会留下文件里已经没有的旧行，而「多余的行」正是要清掉的东西。
 *
 * <h2>为什么 DELETE 与 INSERT 必须在一个事务里</h2>
 * 分开提交会有一段「表是空的」窗口。InnoDB 的 MVCC 让别的会话看不到未提交的删除，
 * 所以在事务里做，读侧要么看到旧的全量、要么看到新的全量 —— 这是必须的，
 * 因为游戏服会把这张表整个读进内存。
 *
 * <h2>失败语义</h2>
 * <ul>
 * <li>解析/校验失败 → <b>一个字节都没写</b>（全量校验在写入之前做完）；</li>
 * <li>多表发布时某张表失败 → 该表事务回滚，<b>已提交的表不回滚</b>；
 *     结论里逐表给出「哪张已生效、哪张没动」，不假装整体成功；</li>
 * <li>写库失败 → 抛 {@link IllegalStateException}（事务已回滚，数据保持原样）。</li>
 * </ul>
 *
 * <p><b>并发</b>：无共享可变状态；{@code Jdbc} 无状态。两次并发刷同一张表会在行锁上串行化，
 * 结果是「后提交的那份生效」。
 */
public final class TableReloadService {

    private static final String INSERT_LOG =
            "INSERT INTO table_reload_log"
                    + " (Env, TargetTable, Source, Digest, RowsWritten, RowsDeleted, Operator, Reason, CreatedAtMs)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    /** 目标库连接（被刷的表在这里）。 */
    private final Jdbc target;

    /** 平台库连接（写 {@code table_reload_log}）。 */
    private final Jdbc log;

    private final GmTableReloadProperties properties;

    private final String env;

    public TableReloadService(Jdbc target, Jdbc log, GmTableReloadProperties properties, String env) {
        if (target == null || log == null || properties == null) {
            throw new IllegalArgumentException("target / log / properties 都不能是 null");
        }
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空（刷库记录要按环境分开）");
        }
        this.target = target;
        this.log = log;
        this.properties = properties;
        this.env = env;
    }

    /** 一次上传里的一份文件。 */
    public record UploadedFile(String fileName, byte[] content) {
    }

    /**
     * 一张表的计划（试运行时就返回它，让人先看清会动什么）。
     *
     * @param table        物理表名
     * @param source       来源文件名
     * @param columns      文件里的列（写入时会换成表里的真实列名）
     * @param rowsToWrite  将要写入的行数
     * @param rowsToDelete 将要删除的现有行数（整表替换：等于表里当前行数）
     * @param digest       该文件内容的 sha256
     */
    public record TablePlan(String table, String source, List<String> columns,
                            int rowsToWrite, int rowsToDelete, String digest) {
    }

    /**
     * 一张表的执行结论。
     *
     * @param table       物理表名
     * @param ok          是否成功（失败时该表事务已回滚）
     * @param rowsWritten 写入行数
     * @param rowsDeleted 删除行数
     * @param detail      失败原因（成功时为空串）
     */
    public record TableOutcome(String table, boolean ok, int rowsWritten, int rowsDeleted, String detail) {
    }

    /**
     * 一次刷库的结果。
     *
     * @param applied  是否真的写了（{@code false} = 试运行）
     * @param env      环境名
     * @param plans    逐表计划
     * @param outcomes 逐表结论；试运行时为空
     */
    public record ReloadResult(boolean applied, String env, List<TablePlan> plans,
                               List<TableOutcome> outcomes) {

        public ReloadResult {
            plans = plans == null ? List.of() : List.copyOf(plans);
            outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
        }

        /** 成功刷新的表数。 */
        public int okCount() {
            int ok = 0;
            for (TableOutcome outcome : outcomes) {
                if (outcome.ok()) {
                    ok++;
                }
            }
            return ok;
        }

        /** 失败的表数。 */
        public int failedCount() {
            return outcomes.size() - okCount();
        }
    }

    /** 已通过校验、可以执行的一张表。 */
    private record Ready(String table, String source, String digest,
                         List<TargetTableSchema.Column> columns,
                         List<Map<String, Object>> rows) {
    }

    /**
     * 刷库：先全量校验，再逐表执行。
     *
     * @param operator 操作员（来自认证会话）
     * @param files    上传的文件（文件名 = 表名）
     * @param reason   为什么刷（可空）
     * @param dryRun   {@code true} 只校验与算计划，不写库
     * @return 结果
     * @throws IllegalArgumentException 任一表校验失败（此时一个字节都没写）
     */
    public ReloadResult reload(String operator, List<UploadedFile> files, String reason, boolean dryRun) {
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("操作员不能为空");
        }
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("没有上传任何文件（一个文件对应一张表，文件名即表名）");
        }
        long total = 0;
        for (UploadedFile file : files) {
            if (file == null || file.content() == null) {
                throw new IllegalArgumentException("上传的文件里有一份是空的");
            }
            total += file.content().length;
        }
        if (total > properties.maxBytes()) {
            throw new IllegalArgumentException("上传内容过大：" + total + " 字节，上限 " + properties.maxBytes());
        }

        // 第一步：全量校验（解析 + 白名单 + 列匹配 + 必填列），任何一张不过就整体拒绝。
        List<Ready> ready = new ArrayList<Ready>(files.size());
        List<TablePlan> plans = new ArrayList<TablePlan>(files.size());
        for (UploadedFile file : files) {
            String table = TableFileParser.tableNameOf(file.fileName());
            if (!properties.allowed(table)) {
                throw new IllegalArgumentException("表 " + table + " 不在白名单里（gm.table-reload.tables）；"
                        + "当前允许：" + properties.tables());
            }
            TableFileParser.ParsedTable parsed = TableFileParser.parse(table, file.fileName(),
                    new String(file.content(), java.nio.charset.StandardCharsets.UTF_8));
            TargetTableSchema.Table schema = new TargetTableSchema(target).read(table);
            // 空数组 = 「这张表现在应该没有行」：只删，不插，列无从推断也不需要推断。
            List<TargetTableSchema.Column> mapped = parsed.rows().isEmpty()
                    ? List.of()
                    : TargetTableSchema.mapColumns(schema, parsed.columns());
            List<String> realColumns = new ArrayList<String>(mapped.size());
            for (TargetTableSchema.Column column : mapped) {
                realColumns.add(column.name());
            }
            ready.add(new Ready(table, file.fileName(), sha256(file.content()), mapped, parsed.rows()));
            plans.add(new TablePlan(table, file.fileName(), realColumns, parsed.rowCount(),
                    countRows(table), sha256(file.content())));
        }

        if (dryRun) {
            return new ReloadResult(false, env, plans, List.of());
        }

        // 第二步：逐表执行（一表一事务）。某张失败不影响已提交的表，结论里逐表写清。
        List<TableOutcome> outcomes = new ArrayList<TableOutcome>(ready.size());
        long nowMs = System.currentTimeMillis();
        for (Ready one : ready) {
            try {
                Applied applied = execute(one, operator, reason, nowMs);
                if (applied.logFailure() == null) {
                    outcomes.add(new TableOutcome(one.table(), true, one.rows().size(),
                            applied.rowsDeleted(), ""));
                } else {
                    // 数据已经换了，只是记录没写进去 —— 不能报「失败」（会让人以为没生效），
                    // 也不能装作没事（记录是事后追责的唯一依据）。
                    outcomes.add(new TableOutcome(one.table(), true, one.rows().size(),
                            applied.rowsDeleted(),
                            "数据已刷新，但记录写入失败：" + applied.logFailure()));
                }
            } catch (RuntimeException e) {
                outcomes.add(new TableOutcome(one.table(), false, 0, 0, describe(e)));
            }
        }
        return new ReloadResult(true, env, plans, outcomes);
    }

    /**
     * 一张表的整表替换：先在目标库事务里 DELETE → INSERT 批，提交成功后再写一条记录。
     *
     * <p><b>为什么记录不在数据事务里</b>：记录表在平台库（{@code table_reload_log}），
     * 与目标库不是同一个连接 —— 强行塞进一个事务只会让人以为它是原子的。
     * 这里明确「数据先提交、记录后写」：记录写失败时，结论里会写清
     * 「数据已刷新，但记录写入失败」，不假装没发生。
     *
     * @return 删掉的行数 + 写记录时的失败原因（成功时为 {@code null}）
     */
    private Applied execute(Ready one, String operator, String reason, long nowMs) {
        String columns = String.join(", ", quoteAll(one.columns()));
        String placeholders = String.join(", ", java.util.Collections.nCopies(one.columns().size(), "?"));
        String insertSql = "INSERT INTO " + quote(one.table()) + " (" + columns + ") VALUES (" + placeholders + ")";
        String deleteSql = "DELETE FROM " + quote(one.table());

        List<Object[]> batch = new ArrayList<Object[]>(one.rows().size());
        for (Map<String, Object> row : one.rows()) {
            Object[] args = new Object[one.columns().size()];
            for (int i = 0; i < one.columns().size(); i++) {
                // BigDecimal / Integer / String / null 原样交给驱动，由它按目标列类型转换。
                args[i] = row.get(one.columns().get(i).name());
            }
            batch.add(args);
        }

        int deleted = target.inTransaction(tx -> {
            int removed = tx.update(deleteSql);
            if (!batch.isEmpty()) {
                tx.batch(insertSql, batch);
            }
            return removed;
        });

        String logFailure = null;
        try {
            log.update(INSERT_LOG, env, one.table(), one.source(), one.digest(), one.rows().size(),
                    deleted, operator, reason == null ? "" : reason, nowMs);
        } catch (RuntimeException e) {
            logFailure = describe(e);
        }
        return new Applied(deleted, logFailure);
    }

    /** 一张表的执行结果（含「记录写失败」这种半成功）。 */
    private record Applied(int rowsDeleted, String logFailure) {
    }

    private static List<String> quoteAll(List<TargetTableSchema.Column> columns) {
        List<String> quoted = new ArrayList<String>(columns.size());
        for (TargetTableSchema.Column column : columns) {
            quoted.add(quote(column.name()));
        }
        return quoted;
    }

    /** 反引号包起来：列名/表名可能撞保留字（{@code key}、{@code value}、{@code order}）。 */
    private static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private int countRows(String table) {
        return target.query("SELECT COUNT(*) AS C FROM " + quote(table), rs -> rs.getInt("C")).get(0);
    }

    private static String describe(RuntimeException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /** 内容摘要：同一份文件重复刷会得到同一个值，便于「这份是不是已经刷过」的核对。 */
    static String sha256(byte[] content) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不提供 SHA-256", e);
        }
    }
}
