package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>策略文本的编解码</b>：{@link RiskPolicy} 与一份 {@code risk-policy.yml} 互转。
 *
 * <h2>为什么不用 YAML 库</h2>
 * {@code risk} 模块是纯计算、零第三方依赖（会被登录服与游戏服同时依赖）。
 * 策略文件只需要「段落 + 标量 + 一个映射 + 一个列表」，用缩进的极小子集就够：
 * 无依赖、可读、出错时能指名行号。
 *
 * <h2>格式（{@code #} 注释与空行忽略；两空格缩进）</h2>
 * <pre>
 * thresholds:
 *   accountsForL5: 10
 *   minIntervalMsForL4: 20
 * trust:
 *   trustedRequiresRealName: true
 *   trustedMinConsecutiveDays: 7
 * mobile:
 *   maxClockSkewMs: 600000
 *   powDifficultyByClass:
 *     low: 16
 *   reportBatchSize: 20
 *   reportRetrySeconds: [5, 30, 120]
 * </pre>
 *
 * <h2>严格</h2>
 * 未知段落 / 未知键 / 值非法一律抛 {@link IllegalArgumentException} 并指名来源与行号：
 * 配错一个键名而静默用默认值，等于让阈值「看起来配了但其实没生效」。
 * 缺的键用默认值（一个空文件等于 {@link RiskPolicy#defaults()}）。
 */
public final class RiskPolicyCodec {

    private static final String SECTION_THRESHOLDS = "thresholds";
    private static final String SECTION_TRUST = "trust";
    private static final String SECTION_MOBILE = "mobile";
    private static final String SECTION_POW = "powDifficultyByClass";

    private static final List<String> THRESHOLD_KEYS = List.of("accountsForL5", "loginFailuresForL4",
            "throttleHitsForL4", "gateRejectsForL4", "maxRepeatForL5", "minIntervalMsForL4");

    private static final List<String> TRUST_KEYS = List.of("trustedRequiresRealName",
            "trustedMinConsecutiveDays");

    private static final List<String> MOBILE_KEYS = List.of("maxClockSkewMs", "reportBatchSize",
            "reportRetrySeconds");

    private RiskPolicyCodec() {
    }

    /**
     * 解析。
     *
     * @param text 策略文本（可为空 = 默认策略）
     * @return 策略
     * @throws IllegalArgumentException 格式或取值非法
     */
    public static RiskPolicy decode(String text) {
        RiskPolicy.Thresholds thresholds = RiskPolicy.Thresholds.DEFAULT;
        RiskPolicy.Trust trust = RiskPolicy.Trust.DEFAULT;
        RiskPolicy.Mobile mobile = RiskPolicy.Mobile.DEFAULT;
        if (text == null || text.isBlank()) {
            return new RiskPolicy(thresholds, trust, mobile);
        }
        Map<String, Long> thresholdValues = new LinkedHashMap<>();
        Map<String, String> trustValues = new LinkedHashMap<>();
        Map<String, String> mobileValues = new LinkedHashMap<>();
        Map<String, Integer> powValues = new LinkedHashMap<>();

        String section = null;
        String subSection = null;
        String[] lines = text.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String line = stripComment(raw).stripTrailing();
            if (line.isBlank()) {
                continue;
            }
            int indent = 0;
            while (indent < line.length() && line.charAt(indent) == ' ') {
                indent++;
            }
            if (indent % 2 != 0) {
                throw error(i, "缩进必须是两个空格的倍数");
            }
            String body = line.substring(indent);
            int colon = body.indexOf(':');
            if (colon <= 0) {
                throw error(i, "缺少「键: 值」：" + body);
            }
            String name = body.substring(0, colon).trim();
            String value = body.substring(colon + 1).trim();
            if (indent == 0) {
                if (!value.isEmpty()) {
                    throw error(i, "顶层只能是段落（" + name + ":）");
                }
                if (!List.of(SECTION_THRESHOLDS, SECTION_TRUST, SECTION_MOBILE).contains(name)) {
                    throw error(i, "未知段落：" + name);
                }
                section = name;
                subSection = null;
            } else if (indent == 2) {
                if (SECTION_POW.equals(name) && section.equals(SECTION_MOBILE)) {
                    if (!value.isEmpty()) {
                        throw error(i, SECTION_POW + " 是映射，不能有值");
                    }
                    subSection = SECTION_POW;
                    continue;
                }
                subSection = null;
                switch (section) {
                    case SECTION_THRESHOLDS -> {
                        requireKnown(i, THRESHOLD_KEYS, name);
                        thresholdValues.put(name, parseLong(i, name, value));
                    }
                    case SECTION_TRUST -> {
                        requireKnown(i, TRUST_KEYS, name);
                        trustValues.put(name, value);
                    }
                    case SECTION_MOBILE -> {
                        requireKnown(i, MOBILE_KEYS, name);
                        mobileValues.put(name, value);
                    }
                    default -> throw error(i, "键不在任何段落里：" + name);
                }
            } else if (indent == 4 && SECTION_POW.equals(subSection)) {
                powValues.put(name, (int) parseLong(i, name, value));
            } else {
                throw error(i, "缩进层级不合法：" + body);
            }
        }

        // ---- thresholds（每个键都必须认识）
        if (!thresholdValues.isEmpty()) {
            thresholds = new RiskPolicy.Thresholds(
                    threshold(thresholdValues, "accountsForL5", RiskPolicy.Thresholds.DEFAULT.accountsForL5()),
                    threshold(thresholdValues, "loginFailuresForL4", RiskPolicy.Thresholds.DEFAULT.loginFailuresForL4()),
                    threshold(thresholdValues, "throttleHitsForL4", RiskPolicy.Thresholds.DEFAULT.throttleHitsForL4()),
                    threshold(thresholdValues, "gateRejectsForL4", RiskPolicy.Thresholds.DEFAULT.gateRejectsForL4()),
                    (int) threshold(thresholdValues, "maxRepeatForL5", RiskPolicy.Thresholds.DEFAULT.maxRepeatForL5()),
                    threshold(thresholdValues, "minIntervalMsForL4", RiskPolicy.Thresholds.DEFAULT.minIntervalMsForL4()));
            rejectUnknown(thresholdValues);
        }
        // ---- trust
        if (!trustValues.isEmpty()) {
            boolean requiresRealName = parseBoolean("trustedRequiresRealName",
                    trustValues.getOrDefault("trustedRequiresRealName",
                            Boolean.toString(RiskPolicy.Trust.DEFAULT.trustedRequiresRealName())));
            int minDays = (int) parseLong("trustedMinConsecutiveDays",
                    trustValues.getOrDefault("trustedMinConsecutiveDays",
                            Integer.toString(RiskPolicy.Trust.DEFAULT.trustedMinConsecutiveDays())));
            trustValues.remove("trustedRequiresRealName");
            trustValues.remove("trustedMinConsecutiveDays");
            rejectUnknown(trustValues);
            trust = new RiskPolicy.Trust(requiresRealName, minDays);
        }
        // ---- mobile
        if (!mobileValues.isEmpty() || !powValues.isEmpty()) {
            RiskPolicy.Mobile defaults = RiskPolicy.Mobile.DEFAULT;
            long skew = parseLong("maxClockSkewMs", mobileValues.getOrDefault("maxClockSkewMs",
                    Long.toString(defaults.maxClockSkewMs())));
            int batch = (int) parseLong("reportBatchSize", mobileValues.getOrDefault("reportBatchSize",
                    Integer.toString(defaults.reportBatchSize())));
            List<Integer> retry = mobileValues.containsKey("reportRetrySeconds")
                    ? parseList("reportRetrySeconds", mobileValues.get("reportRetrySeconds"))
                    : defaults.reportRetrySeconds();
            Map<String, Integer> pow = powValues.isEmpty() ? defaults.powDifficultyByClass() : powValues;
            mobileValues.remove("maxClockSkewMs");
            mobileValues.remove("reportBatchSize");
            mobileValues.remove("reportRetrySeconds");
            rejectUnknown(mobileValues);
            mobile = new RiskPolicy.Mobile(skew, pow, batch, retry);
        }
        return new RiskPolicy(thresholds, trust, mobile);
    }

    /** 编码（字段顺序固定，便于 diff）。 */
    public static String encode(RiskPolicy policy) {
        RiskPolicy p = policy == null ? RiskPolicy.defaults() : policy;
        StringBuilder out = new StringBuilder();
        out.append(SECTION_THRESHOLDS).append(":\n");
        RiskPolicy.Thresholds t = p.thresholds();
        out.append("  accountsForL5: ").append(t.accountsForL5()).append('\n');
        out.append("  loginFailuresForL4: ").append(t.loginFailuresForL4()).append('\n');
        out.append("  throttleHitsForL4: ").append(t.throttleHitsForL4()).append('\n');
        out.append("  gateRejectsForL4: ").append(t.gateRejectsForL4()).append('\n');
        out.append("  maxRepeatForL5: ").append(t.maxRepeatForL5()).append('\n');
        out.append("  minIntervalMsForL4: ").append(t.minIntervalMsForL4()).append('\n');
        out.append(SECTION_TRUST).append(":\n");
        out.append("  trustedRequiresRealName: ").append(p.trust().trustedRequiresRealName()).append('\n');
        out.append("  trustedMinConsecutiveDays: ").append(p.trust().trustedMinConsecutiveDays()).append('\n');
        out.append(SECTION_MOBILE).append(":\n");
        out.append("  maxClockSkewMs: ").append(p.mobile().maxClockSkewMs()).append('\n');
        out.append("  ").append(SECTION_POW).append(":\n");
        p.mobile().powDifficultyByClass().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> out.append("    ").append(e.getKey()).append(": ").append(e.getValue()).append('\n'));
        out.append("  reportBatchSize: ").append(p.mobile().reportBatchSize()).append('\n');
        out.append("  reportRetrySeconds: ").append(p.mobile().reportRetrySeconds()).append('\n');
        return out.toString();
    }

    // ------------------------------------------------------------------ 小工具

    private static String stripComment(String line) {
        int hash = line.indexOf('#');
        return hash < 0 ? line : line.substring(0, hash);
    }

    private static IllegalArgumentException error(int lineIndex, String message) {
        return new IllegalArgumentException("策略文件第 " + (lineIndex + 1) + " 行：" + message);
    }

    private static long parseLong(int lineIndex, String name, String value) {
        return parseLong(name, value, lineIndex);
    }

    private static long parseLong(String name, String value) {
        return parseLong(name, value, -1);
    }

    private static long parseLong(String name, String value, int lineIndex) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            String where = lineIndex >= 0 ? "（第 " + (lineIndex + 1) + " 行）" : "";
            throw new IllegalArgumentException("「" + name + "」不是整数：" + value + where);
        }
    }

    private static boolean parseBoolean(String name, String value) {
        if ("true".equalsIgnoreCase(value.trim())) {
            return true;
        }
        if ("false".equalsIgnoreCase(value.trim())) {
            return false;
        }
        throw new IllegalArgumentException("「" + name + "」不是 true/false：" + value);
    }

    /** {@code [5, 30, 120]} → 列表。 */
    private static List<Integer> parseList(String name, String value) {
        String body = value.trim();
        if (!body.startsWith("[") || !body.endsWith("]")) {
            throw new IllegalArgumentException("「" + name + "」必须是 [a, b, c] 形式：" + value);
        }
        String inner = body.substring(1, body.length() - 1).trim();
        List<Integer> result = new ArrayList<>();
        if (inner.isEmpty()) {
            return result;
        }
        for (String part : inner.split(",")) {
            result.add((int) parseLong(name, part));
        }
        return result;
    }

    private static long threshold(Map<String, Long> values, String name, long fallback) {
        Long value = values.remove(name);
        return value == null ? fallback : value;
    }

    private static void requireKnown(int lineIndex, List<String> known, String name) {
        if (!known.contains(name)) {
            throw error(lineIndex, "未知键：" + name + "（允许 " + known + "）");
        }
    }

    private static void rejectUnknown(Map<String, ?> remaining) {
        if (!remaining.isEmpty()) {
            throw new IllegalArgumentException("未知策略键：" + remaining.keySet());
        }
    }
}
