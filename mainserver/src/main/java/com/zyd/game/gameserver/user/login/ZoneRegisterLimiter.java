package com.zyd.game.gameserver.user.login;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * <b>区服累计注册人数上限的唯一写入口</b>（资源库 {@code zone_register_counter} /
 * {@code zone_register_reservation}，DDL 见 {@code db/schema/07-resource.schema.sql}）。
 *
 * <h2>状态机</h2>
 * <ul>
 *   <li><b>PENDING(0)</b>：已占用幂等键 {@code (AccountId, ZoneUnitId)}，尚未增加计数；</li>
 *   <li><b>RESERVED(1)</b>：条件更新 {@code RegisterCount < max} 成功（已计入），等待 account2zone 落库确认；</li>
 *   <li><b>CONFIRMED(2)</b>：account2zone 已落库；该行保留作「这个账号在该单元注册过」的幂等记录。
 *       若角色之后被删除（account2zone 行消失），再次创建时从 CONFIRMED 复位为 PENDING，重新占用一个历史名额。</li>
 * </ul>
 *
 * <h2>并发与重试</h2>
 * <ul>
 *   <li>名额扣减是单条条件 UPDATE：{@code RegisterCount = RegisterCount + 1 WHERE RegisterCount < ?}，
 *       多进程/多网关并发也不会超发；</li>
 *   <li>同一账号并发选服时只有一个请求持有有效预留（Token 匹配才能 confirm/release）；
 *       另一个请求收到 {@link InProgressException}（网关表现为 503 可重试），不会双扣；</li>
 *   <li>进程在 RESERVED 后崩溃（未建号）时，其他请求超过 {@link #RESERVATION_TTL_MS} 可接管该预留：
 *       计数已包含该名额，接管不重复加计数；PENDING 超时接管才执行计数；
 *       释放永远先删自己 Token 的行再减计数（崩溃至多留下偏大计数，不会超发）；</li>
 *   <li>owner 切换不需要搬状态：计数与预留都在资源库，不依赖节点内存。</li>
 * </ul>
 *
 * <h2>为什么用两条 SQL 而非跨库事务</h2>
 * account2zone 在 account 分片库、计数在 resource 库，且游戏服热路径不开显式事务。
 * 这里用单条条件更新（Count）+ 状态机（Reservation）实现可补偿的原子性；对账脚本按
 * account2zone 与 RESERVED 行修复未确认/未建号的残留。
 *
 * <p><b>并发</b>：无状态（只持有线程安全的 {@link SqlExecutor} 与时钟），可被任意线程调用。
 */
public final class ZoneRegisterLimiter {

    /**
     * 超时未完成的预留可被同账号后续请求接管；避免进程崩溃后账号永久卡在「创建中」。
     */
    public static final long RESERVATION_TTL_MS = 30_000L;

    private static final int MAX_ATTEMPTS = 8;

    private static final String SQL_ENSURE_COUNTER =
            "INSERT IGNORE INTO zone_register_counter(ZoneUnitId, RegisterCount, UpdatedAtMs) VALUES (?, 0, ?)";

    private static final String SQL_TRY_COUNT =
            "UPDATE zone_register_counter SET RegisterCount = RegisterCount + 1, UpdatedAtMs = ? "
                    + "WHERE ZoneUnitId = ? AND RegisterCount < ?";

    private static final String SQL_RELEASE_COUNT =
            "UPDATE zone_register_counter SET RegisterCount = RegisterCount - 1, UpdatedAtMs = ? "
                    + "WHERE ZoneUnitId = ? AND RegisterCount > 0";

    private static final String SQL_SELECT_RESERVATION =
            "SELECT ZoneId, State, Token, ReservedAtMs FROM zone_register_reservation "
                    + "WHERE AccountId = ? AND ZoneUnitId = ?";

    private static final String SQL_INSERT_PENDING =
            "INSERT IGNORE INTO zone_register_reservation"
                    + "(AccountId, ZoneUnitId, ZoneId, State, Token, ReservedAtMs, UpdatedAtMs) "
                    + "VALUES (?, ?, ?, 0, ?, ?, ?)";

    private static final String SQL_MARK_RESERVED =
            "UPDATE zone_register_reservation SET State = 1, UpdatedAtMs = ? "
                    + "WHERE AccountId = ? AND ZoneUnitId = ? AND Token = ? AND State = 0";

    private static final String SQL_CONFIRM =
            "UPDATE zone_register_reservation SET State = 2, UpdatedAtMs = ? "
                    + "WHERE AccountId = ? AND ZoneUnitId = ? AND Token = ? AND State = 1";

    private static final String SQL_DELETE_OWN =
            "DELETE FROM zone_register_reservation WHERE AccountId = ? AND ZoneUnitId = ? "
                    + "AND Token = ? AND State IN (0, 1)";

    private static final String SQL_RETAKE_PENDING =
            "UPDATE zone_register_reservation SET Token = ?, ReservedAtMs = ?, UpdatedAtMs = ? "
                    + "WHERE AccountId = ? AND ZoneUnitId = ? AND State = 0 AND Token = ? AND ReservedAtMs = ?";

    private static final String SQL_RETAKE_RESERVED =
            "UPDATE zone_register_reservation SET Token = ?, ReservedAtMs = ?, UpdatedAtMs = ? "
                    + "WHERE AccountId = ? AND ZoneUnitId = ? AND State = 1 AND Token = ? AND ReservedAtMs = ?";

    private static final String SQL_RESET_CONFIRMED =
            "UPDATE zone_register_reservation SET ZoneId = ?, State = 0, Token = ?, ReservedAtMs = ?, UpdatedAtMs = ? "
                    + "WHERE AccountId = ? AND ZoneUnitId = ? AND State = 2 AND Token = ?";

    private static final String SQL_SELECT_COUNT =
            "SELECT RegisterCount FROM zone_register_counter WHERE ZoneUnitId = ?";

    private static final AtomicReference<ZoneRegisterLimiter> INSTANCE = new AtomicReference<ZoneRegisterLimiter>();

    private final SqlExecutor executor;
    private final LongSupplier clock;
    private final long reservationTtlMs;

    public ZoneRegisterLimiter(SqlExecutor executor) {
        this(executor, System::currentTimeMillis, RESERVATION_TTL_MS);
    }

    public ZoneRegisterLimiter(SqlExecutor executor, LongSupplier clock) {
        this(executor, clock, RESERVATION_TTL_MS);
    }

    ZoneRegisterLimiter(SqlExecutor executor, LongSupplier clock, long reservationTtlMs) {
        this.executor = Objects.requireNonNull(executor, "executor 不能为 null");
        this.clock = Objects.requireNonNull(clock, "clock 不能为 null");
        if (reservationTtlMs <= 0) {
            throw new IllegalArgumentException("reservationTtlMs 必须为正：" + reservationTtlMs);
        }
        this.reservationTtlMs = reservationTtlMs;
    }

    /**
     * 生产单例：懒取资源库执行器（不把连库时点提前到类初始化）。
     */
    public static ZoneRegisterLimiter instance() {
        ZoneRegisterLimiter current = INSTANCE.get();
        if (current != null) {
            return current;
        }
        ZoneRegisterLimiter created = new ZoneRegisterLimiter(
                DbManager.getInstance().asSqlExecutor(DbNames.RESOURCE), System::currentTimeMillis);
        if (INSTANCE.compareAndSet(null, created)) {
            return created;
        }
        return INSTANCE.get();
    }

    /**
     * 测试用：丢弃缓存的单例，使下一次调用按当前 DbManager 重新取资源库。
     */
    static void resetForTest() {
        INSTANCE.set(null);
    }

    private static String newToken() {
        return UUID.randomUUID().toString();
    }

    /**
     * 为「新建角色」占用一个注册名额。
     *
     * @param accountId        账号 id
     * @param zoneUnitId       合服单元 id（有效区服所属单元）
     * @param zoneId           本次解析出的有效区服 id（仅用于审计/对账）
     * @param maxRegisterCount 当前区服配置的注册上限（必须 &gt; 0）
     * @return 预留；达到上限返回空
     * @throws InProgressException 同账号同单元已有未完成的创建请求
     */
    public Optional<Reservation> reserve(long accountId, int zoneUnitId, int zoneId, int maxRegisterCount) {
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId 必须为正：" + accountId);
        }
        if (zoneUnitId <= 0) {
            throw new IllegalArgumentException("zoneUnitId 必须为正：" + zoneUnitId);
        }
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId);
        }
        if (maxRegisterCount <= 0) {
            throw new IllegalArgumentException("maxRegisterCount 必须为正：" + maxRegisterCount);
        }
        long nowMs = clock.getAsLong();
        executor.update(SQL_ENSURE_COUNTER, zoneUnitId, nowMs);

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            long attemptNow = clock.getAsLong();
            ReservationRow existing = selectRow(accountId, zoneUnitId);
            if (existing == null) {
                String token = newToken();
                int inserted = executor.update(SQL_INSERT_PENDING, accountId, zoneUnitId, zoneId,
                        token, attemptNow, attemptNow);
                if (inserted == 1) {
                    return countAndMarkReserved(accountId, zoneUnitId, zoneId, token, maxRegisterCount, attemptNow);
                }
                continue;
            }
            switch (existing.state) {
                case 0 -> {
                    if (isFresh(existing, attemptNow)) {
                        throw new InProgressException("注册预留正在创建中：accountId=" + accountId
                                + " zoneUnitId=" + zoneUnitId);
                    }
                    String token = newToken();
                    int taken = executor.update(SQL_RETAKE_PENDING, token, attemptNow, attemptNow,
                            accountId, zoneUnitId, existing.token, existing.reservedAtMs);
                    if (taken == 1) {
                        return countAndMarkReserved(accountId, zoneUnitId, zoneId, token,
                                maxRegisterCount, attemptNow);
                    }
                }
                case 1 -> {
                    if (isFresh(existing, attemptNow)) {
                        throw new InProgressException("注册预留正在创建中：accountId=" + accountId
                                + " zoneUnitId=" + zoneUnitId);
                    }
                    // 计数已包含该名额：接管只刷新令牌/时间，不重复加计数。
                    String token = newToken();
                    int taken = executor.update(SQL_RETAKE_RESERVED, token, attemptNow, attemptNow,
                            accountId, zoneUnitId, existing.token, existing.reservedAtMs);
                    if (taken == 1) {
                        return Optional.of(new Reservation(accountId, zoneUnitId, zoneId, token, false));
                    }
                }
                case 2 -> {
                    // 上一轮已确认的角色已被删除（调用方在 reserve 前已确认 account2zone 无映射）：
                    // 这是新的历史注册，复位幂等键后重新占用一个新名额。
                    String token = newToken();
                    int reset = executor.update(SQL_RESET_CONFIRMED, zoneId, token, attemptNow, attemptNow,
                            accountId, zoneUnitId, existing.token);
                    if (reset == 1) {
                        return countAndMarkReserved(accountId, zoneUnitId, zoneId, token,
                                maxRegisterCount, attemptNow);
                    }
                }
                default -> throw new IllegalStateException("zone_register_reservation 非法 State="
                        + existing.state + " accountId=" + accountId + " zoneUnitId=" + zoneUnitId);
            }
        }
        throw new IllegalStateException("连续 " + MAX_ATTEMPTS + " 次占用注册预留失败：accountId=" + accountId
                + " zoneUnitId=" + zoneUnitId + "（异常并发或预留表被手工改动）");
    }

    /**
     * 建号映射落库后确认预留（状态 RESERVED → CONFIRMED）。
     *
     * @return true = 本次确认成功；false = 预留已被接管/状态不符（由对账/重试处理）
     */
    public boolean confirm(Reservation reservation) {
        Objects.requireNonNull(reservation, "reservation");
        int updated = executor.update(SQL_CONFIRM, clock.getAsLong(), reservation.accountId,
                reservation.zoneUnitId, reservation.token);
        return updated == 1;
    }

    /**
     * 建号失败/并发冲突时释放自己持有的预留：先删 Token 匹配的行，再回退计数。
     * 只有 RESERVED/PENDING 可释放；CONFIRMED 不会被删除。
     *
     * @return true = 释放并回退了计数
     */
    public boolean release(Reservation reservation) {
        Objects.requireNonNull(reservation, "reservation");
        int deleted = executor.update(SQL_DELETE_OWN, reservation.accountId, reservation.zoneUnitId,
                reservation.token);
        if (deleted != 1) {
            return false;
        }
        executor.update(SQL_RELEASE_COUNT, clock.getAsLong(), reservation.zoneUnitId);
        return true;
    }

    /**
     * 当前累计注册数（只读诊断/对账用；行不存在返回 0）。
     */
    public long currentCount(int zoneUnitId) {
        OptionalLong count = executor.queryLong(SQL_SELECT_COUNT, zoneUnitId);
        return count.isPresent() ? count.getAsLong() : 0L;
    }

    private Optional<Reservation> countAndMarkReserved(long accountId, int zoneUnitId, int zoneId,
                                                       String token, int maxRegisterCount, long nowMs) {
        int counted = executor.update(SQL_TRY_COUNT, nowMs, zoneUnitId, maxRegisterCount);
        if (counted == 0) {
            // 名额已满：删掉本次 PENDING 行（未计数），幂等键释放给后续重试/重选服。
            executor.update(SQL_DELETE_OWN, accountId, zoneUnitId, token);
            return Optional.empty();
        }
        int marked = executor.update(SQL_MARK_RESERVED, nowMs, accountId, zoneUnitId, token);
        if (marked != 1) {
            // 极端窗口：预留已被接管/删除，回退刚加的计数，避免无主占用名额。
            executor.update(SQL_RELEASE_COUNT, nowMs, zoneUnitId);
            throw new IllegalStateException("注册预留状态在计数后被改变：accountId=" + accountId
                    + " zoneUnitId=" + zoneUnitId);
        }
        return Optional.of(new Reservation(accountId, zoneUnitId, zoneId, token, true));
    }

    private ReservationRow selectRow(long accountId, int zoneUnitId) {
        RowMapper<ReservationRow> mapper = rs -> new ReservationRow(
                rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getLong(4));
        return executor.queryOne(SQL_SELECT_RESERVATION, mapper, accountId, zoneUnitId).orElse(null);
    }

    private boolean isFresh(ReservationRow row, long nowMs) {
        return nowMs - row.reservedAtMs < reservationTtlMs;
    }

    /**
     * 一次成功占用名额的预留；必须最终 {@link #confirm} 或 {@link #release}。
     */
    public static final class Reservation {
        private final long accountId;
        private final int zoneUnitId;
        private final int zoneId;
        private final String token;
        /**
         * true = 本次调用新增了一个计数；false = 接管了已计数但超时未确认的旧预留。
         */
        private final boolean incremented;

        private Reservation(long accountId, int zoneUnitId, int zoneId, String token, boolean incremented) {
            this.accountId = accountId;
            this.zoneUnitId = zoneUnitId;
            this.zoneId = zoneId;
            this.token = token;
            this.incremented = incremented;
        }

        /**
         * 本次预留是否新增了计数。并发冲突复用已有角色时：新增计数的预留应释放，
         * 接管旧计数的预留不能释放（否则会把已创建角色的名额扣回去）。
         */
        public boolean incremented() {
            return incremented;
        }

        public long accountId() {
            return accountId;
        }

        public int zoneUnitId() {
            return zoneUnitId;
        }

        public int zoneId() {
            return zoneId;
        }

        public String token() {
            return token;
        }

        @Override
        public String toString() {
            return "Reservation[accountId=" + accountId + ", zoneUnitId=" + zoneUnitId
                    + ", zoneId=" + zoneId + "]";
        }
    }

    /**
     * 同账号同单元已有进行中的创建请求（或刚过期的预留正在被接管）。调用方按可重试失败处理。
     */
    public static final class InProgressException extends IllegalStateException {
        public InProgressException(String message) {
            super(message);
        }
    }

    private static final class ReservationRow {
        private final int zoneId;
        private final int state;
        private final String token;
        private final long reservedAtMs;

        private ReservationRow(int zoneId, int state, String token, long reservedAtMs) {
            this.zoneId = zoneId;
            this.state = state;
            this.token = token;
            this.reservedAtMs = reservedAtMs;
        }
    }
}
