package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * <b>决策面信号键的规范与编解码</b>（纯计算，不依赖 Redis）。
 *
 * <h2>键结构（产品前缀 + 按来源分键）</h2>
 * <pre>
 * rs:{product}:sig:d:{deviceId}:{src}   -> "window=1700000000000 accounts=12 loginFail=3 throttled=40 gateRejected=2 maxRepeat=15 minInterval=18 trust=BASIC"
 * rs:{product}:sig:i:{ip}:{src}         -> 同上
 * rs:{product}:sig:a:{accountId}:{src}  -> 同上
 * rs:{product}:sig:u:{userId}:{src}     -> 同上
 * </pre>
 * {@code product} 由部署配置（同一 Redis 实例上多款游戏互不覆盖）；
 * {@code src} 是写入方短名（{@code gs} 游戏服、{@code ls} 登录服、{@code gm} 决策面回写…）。
 * 每个写入方只写自己的键，<b>两个进程不会互相覆盖</b>；读取方用 {@link #merge} 合并。
 *
 * <h2>为什么是覆盖而不是 INCR</h2>
 * 计数窗口本身会滚动（{@code RiskFactAggregator} 60 秒窗口），累加会让 10 分钟前的劣迹
 * 永远留在键里，人手处理后也不会消退。覆盖写把「衰减」交给上游的窗口，键只负责传输；
 * 历史由明细表（{@code risk_signal_log}）承担，不需要在 Redis 里再存一份。
 *
 * <h2>为什么合并规则在这里</h2>
 * 写入方（{@code mainserver} / {@code loginserver}）与读取方（GM 决策面）是两个进程，
 * 格式与合并口径必须只有一份定义，否则一边改字段另一边静默读成 0。
 *
 * <h2>严格解码</h2>
 * 键必须带来源段，值必须恰好包含全部已知字段：缺字段、多字段、键格式不对都视为损坏
 * （读取方跳过并计数）。平台尚未上线，没有需要兼容的旧格式；宁可响亮失败，
 * 也不要让版本不一致的写入方静默读成 0。
 *
 * @param type       实体类型短码（{@code a} / {@code d} / {@code i} / {@code u}）
 * @param id         实体 id
 * @param src        来源短名（键的最后一段）
 * @param windowMs   上游计数窗口起点（毫秒）
 * @param accountCount 关联账号数
 * @param loginFailures 登录失败数
 * @param throttleHits 限频次数
 * @param gateRejects 门禁拒绝数
 * @param maxRepeat  周期连击
 * @param minIntervalMs 最小间隔；没有样本为 -1
 * @param trustTier  信任档位名（{@code BASIC} / {@code TRUSTED}）
 */
public record RiskEntitySignal(String type, String id, String src, long windowMs,
                               long accountCount, long loginFailures, long throttleHits,
                               long gateRejects, int maxRepeat, long minIntervalMs,
                               String trustTier) {

    /** 键前缀（产品段之后）。 */
    public static final String KEY_PREFIX = "sig:";

    /** 键的根前缀（产品段之前）。 */
    public static final String ROOT_PREFIX = "rs:";

    /** 未配置产品名时的默认值。 */
    public static final String DEFAULT_PRODUCT = "default";

    /** 值的默认 TTL（秒）：覆盖两个决策周期，又不会让停摆的写入方留下永久脏数据。 */
    public static final int DEFAULT_TTL_SECONDS = 600;

    private static final Pattern SRC_PATTERN = Pattern.compile("[a-z0-9_-]{1,16}");

    /** 产品短名：小写字母、数字与连字符。 */
    private static final Pattern PRODUCT_PATTERN = Pattern.compile("[a-z0-9-]{1,16}");

    /** 值的全部字段（顺序固定）。 */
    private static final List<String> FIELDS = List.of("window", "accounts", "loginFail", "throttled",
            "gateRejected", "maxRepeat", "minInterval", "trust");

    public RiskEntitySignal {
        if (type == null || type.isBlank() || id == null || id.isBlank()) {
            throw new IllegalArgumentException("type / id 不能为空");
        }
        if (src == null || !SRC_PATTERN.matcher(src).matches()) {
            throw new IllegalArgumentException("来源短名非法（需要 [a-z0-9_-]{1,16}）：" + src);
        }
        if (windowMs <= 0) {
            throw new IllegalArgumentException("windowMs 必须为正：" + windowMs);
        }
        if (accountCount < 0 || loginFailures < 0 || throttleHits < 0 || gateRejects < 0
                || maxRepeat < 0) {
            throw new IllegalArgumentException("计数不能为负");
        }
        if (trustTier == null || trustTier.isBlank()) {
            trustTier = "BASIC";
        }
    }

    /** 本信号在存储里的键（默认产品名 + 来源段）。 */
    public String key() {
        return key(DEFAULT_PRODUCT, type, id, src);
    }

    /** 键拼装（集中在这里，调用点不许手拼）。 */
    public static String key(String type, String id, String src) {
        return key(DEFAULT_PRODUCT, type, id, src);
    }

    /**
     * 键拼装。
     *
     * @param product 产品短名（{@code [a-z0-9-]{1,16}}）；{@code null / 空} 用 {@link #DEFAULT_PRODUCT}
     */
    public static String key(String product, String type, String id, String src) {
        String prod = product == null || product.isBlank() ? DEFAULT_PRODUCT : product.trim();
        if (!PRODUCT_PATTERN.matcher(prod).matches()) {
            throw new IllegalArgumentException("产品短名非法（需要 [a-z0-9-]{1,16}）：" + prod);
        }
        if (type == null || type.isBlank() || id == null || id.isBlank()) {
            throw new IllegalArgumentException("type / id 不能为空");
        }
        if (src == null || !SRC_PATTERN.matcher(src).matches()) {
            throw new IllegalArgumentException("来源短名非法（需要 [a-z0-9_-]{1,16}）：" + src);
        }
        return ROOT_PREFIX + prod + ":" + KEY_PREFIX + type + ":" + id + ":" + src;
    }

    /** 编码成值（字段顺序固定，空格分隔；来源在键里，不在值里）。 */
    public String encode() {
        return "window=" + windowMs + " accounts=" + accountCount + " loginFail=" + loginFailures
                + " throttled=" + throttleHits + " gateRejected=" + gateRejects
                + " maxRepeat=" + maxRepeat + " minInterval=" + minIntervalMs
                + " trust=" + trustTier;
    }

    /**
     * 解码一个值（严格：字段必须恰好齐全）。
     *
     * @param type 实体类型短码（键里拆出来的）
     * @param id   实体 id（键里拆出来的）
     * @param src  来源短名（键里拆出来的）
     * @param raw  值
     * @return 解析结果
     * @throws IllegalArgumentException raw 不是本格式（缺字段、多字段、重复字段、值非法）
     */
    public static RiskEntitySignal decode(String type, String id, String src, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("信号值为空");
        }
        Map<String, String> values = new LinkedHashMap<>(FIELDS.size());
        for (String part : raw.trim().split("\\s+")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("信号值字段非法：" + part);
            }
            String name = part.substring(0, eq);
            if (!FIELDS.contains(name)) {
                throw new IllegalArgumentException("未知信号字段：" + name);
            }
            if (values.put(name, part.substring(eq + 1)) != null) {
                throw new IllegalArgumentException("重复信号字段：" + name);
            }
        }
        for (String field : FIELDS) {
            if (!values.containsKey(field)) {
                throw new IllegalArgumentException("缺少信号字段：" + field);
            }
        }
        return new RiskEntitySignal(type, id, src,
                longField(values, "window"),
                longField(values, "accounts"),
                longField(values, "loginFail"),
                longField(values, "throttled"),
                longField(values, "gateRejected"),
                (int) longField(values, "maxRepeat"),
                longField(values, "minInterval"),
                values.get("trust"));
    }

    /**
     * 从一个键与值解码。
     *
     * <p>键必须是 {@code rs:<product>:sig:<type>:<id>:<src>}。
     *
     * @return 键格式不对或值损坏时为 {@code null}（读取方据此跳过）
     */
    public static RiskEntitySignal fromKeyValue(String key, String raw) {
        if (key == null || !key.startsWith(ROOT_PREFIX)) {
            return null;
        }
        String[] parts = key.substring(ROOT_PREFIX.length()).split(":", -1);
        // product, sig, type, id, src
        if (parts.length != 5 || !KEY_PREFIX.equals(parts[1] + ":")
                || parts[0].isEmpty() || parts[2].isEmpty() || parts[3].isEmpty() || parts[4].isEmpty()) {
            return null;
        }
        try {
            return decode(parts[2], parts[3], parts[4], raw);
        } catch (IllegalArgumentException e) {
            // 脏值不能当成某个默认实体：跳过并让调用方计数。
            return null;
        }
    }

    /**
     * 合并同一实体的多个来源（决策面读回时用）。
     *
     * <h4>规则</h4>
     * <ul>
     *   <li><b>窗口</b>：取所有信号里最大的窗口；窗口更旧的信号整条丢弃
     *       （迟到的写入不能覆盖更新的证据）。</li>
     *   <li><b>计数</b>（账号数、登录失败、限频、门禁、连击）：取最大值（窗口内计数单调，最大值对迟到写入安全）。</li>
     *   <li><b>最小间隔</b>：取非负值里的最小值；都没有样本时为 {@code -1}。</li>
     *   <li><b>信任档位</b>：取最强（{@code TRUSTED} 胜过 {@code BASIC}）。</li>
     * </ul>
     * 合并结果只用于内存里的证据，不回写存储；来源段记为 {@code merged}。
     *
     * @param signals 同一实体的信号（可为空列表）
     * @return 合并结果；空列表返回 {@code null}
     * @throws IllegalArgumentException 列表里混有不同实体的信号
     */
    public static RiskEntitySignal merge(List<RiskEntitySignal> signals) {
        if (signals == null || signals.isEmpty()) {
            return null;
        }
        RiskEntitySignal first = signals.get(0);
        long maxWindow = 0;
        for (RiskEntitySignal signal : signals) {
            if (!signal.type().equals(first.type()) || !signal.id().equals(first.id())) {
                throw new IllegalArgumentException("只能合并同一实体的信号：" + first.type() + ":"
                        + first.id() + " 与 " + signal.type() + ":" + signal.id());
            }
            maxWindow = Math.max(maxWindow, signal.windowMs());
        }
        long accounts = 0;
        long loginFail = 0;
        long throttled = 0;
        long gateRejected = 0;
        int maxRepeat = 0;
        long minInterval = -1;
        boolean trusted = false;
        Set<String> seenSources = new LinkedHashSet<>();
        for (RiskEntitySignal signal : signals) {
            if (signal.windowMs() < maxWindow) {
                continue; // 迟到写入：窗口更旧
            }
            accounts = Math.max(accounts, signal.accountCount());
            loginFail = Math.max(loginFail, signal.loginFailures());
            throttled = Math.max(throttled, signal.throttleHits());
            gateRejected = Math.max(gateRejected, signal.gateRejects());
            maxRepeat = Math.max(maxRepeat, signal.maxRepeat());
            if (signal.minIntervalMs() >= 0 && (minInterval < 0 || signal.minIntervalMs() < minInterval)) {
                minInterval = signal.minIntervalMs();
            }
            trusted |= "TRUSTED".equals(signal.trustTier());
            seenSources.add(signal.src());
        }
        // 单一来源沿用原名，多来源记为 merged（满足来源短名的形态约束）。
        String src = seenSources.size() == 1 ? seenSources.iterator().next() : "merged";
        return new RiskEntitySignal(first.type(), first.id(), src, maxWindow,
                accounts, loginFail, throttled, gateRejected, maxRepeat, minInterval,
                trusted ? "TRUSTED" : "BASIC");
    }

    /** 信号里非零的计数（用例与日志用）。 */
    public List<String> nonZero() {
        List<String> parts = new ArrayList<>(4);
        if (accountCount > 0) {
            parts.add("accounts=" + accountCount);
        }
        if (loginFailures > 0) {
            parts.add("loginFail=" + loginFailures);
        }
        if (throttleHits > 0) {
            parts.add("throttled=" + throttleHits);
        }
        if (gateRejects > 0) {
            parts.add("gateRejected=" + gateRejects);
        }
        if (maxRepeat > 0) {
            parts.add("maxRepeat=" + maxRepeat);
        }
        return parts;
    }

    private static long longField(Map<String, String> values, String key) {
        String raw = values.get(key);
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("信号字段不是整数：" + key + "=" + raw, e);
        }
    }
}
