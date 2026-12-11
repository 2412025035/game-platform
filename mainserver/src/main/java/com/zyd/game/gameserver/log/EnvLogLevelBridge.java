package com.zyd.game.gameserver.log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.zyd.game.misc.appconfig.AppConfigEntry;

/**
 * <b>{@code ENV} 类配置 → 日志级别的热更桥</b>：把 {@code app_config} 里的
 * {@code Scope='ENV'} 行应用到 log4j2 的运行时级别上。
 *
 * <h2>键的形状</h2>
 * <ul>
 *   <li>{@code GroupName} = <b>logger 名</b>（空串 = 根 logger），例如 {@code com.zyd.game.engine}；</li>
 *   <li>{@code AppKey} = {@value #LEVEL_KEY}；</li>
 *   <li>{@code AppValue} = {@code TRACE/DEBUG/INFO/WARN/ERROR/FATAL/OFF/ALL}（大小写不敏感）。</li>
 * </ul>
 *
 * <h2>为什么 {@code RestartRequired} 优先于热更</h2>
 * 它是运维在 GM 页面上按下的「这一改要重启」的承诺。桥若无视它去热更，运维会得到
 * 一个「标了要重启、其实立刻生效」的世界，下一次真正需要重启的键也会被当成已生效。
 * 所以标了 1 的行只<b>报告</b>（{@code skippedRestartRequired}），不落级别。
 *
 * <h2>非法值为什么不静默用默认值</h2>
 * log4j 的 {@code Level.toLevel("DEBG")} 会<b>静默退回 DEBUG</b> —— 与
 * {@code Boolean.parseBoolean("tru")} 是同一类坑。这里先按白名单校验：
 * {@code failFast=true}（启动期）抛并指名键；{@code false}（周期/显式刷新）记一条
 * {@code skippedInvalid} 消息，保留当前级别。
 *
 * <p><b>并发</b>：无状态（每次调用自带参数与结果），可共享。真正的级别写入由
 * {@link Setter} 的实现负责，log4j 的 {@code Configurator} 本身是线程安全的。
 */
public final class EnvLogLevelBridge {

    /** 键名：{@code GroupName} 是 logger 名，本键是级别。 */
    public static final String LEVEL_KEY = "log.level";

    /** 允许的级别名（log4j 的 {@code Level.toLevel} 对未知值的静默降级正是这里要挡的）。 */
    private static final Set<String> LEVELS =
            Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF", "ALL");

    /** 写一个 logger 的级别；空 logger 名表示根 logger。 */
    public interface Setter {

        /**
         * 设置级别。
         *
         * @param loggerName logger 名；空串表示根 logger
         * @param level      已校验的级别名（大写）
         */
        void setLevel(String loggerName, String level);
    }

    /**
     * 一次应用的结果。
     *
     * @param applied                实际写入的条数
     * @param skippedRestartRequired 标了「要重启」而跳过的条数
     * @param skippedInvalid         值非法而跳过的条数
     * @param messages               每一处跳过的原因（含键名），供调用方原样打日志
     */
    public record Result(int applied, int skippedRestartRequired, int skippedInvalid, List<String> messages) {
    }

    private final Setter setter;

    public EnvLogLevelBridge(Setter setter) {
        if (setter == null) {
            throw new IllegalArgumentException("setter 不能是 null");
        }
        this.setter = setter;
    }

    /**
     * 应用一批配置行（非 ENV、非 {@value #LEVEL_KEY} 的行会被忽略）。
     *
     * @param entries  配置行（可含 BIZ 与其它键，本方法自己过滤）
     * @param failFast 值非法时是否抛（启动期 true，刷新期 false）
     * @return 结果
     * @throws IllegalArgumentException {@code failFast} 且某个键的值非法（消息指名键）
     */
    public Result apply(List<AppConfigEntry> entries, boolean failFast) {
        int applied = 0;
        int skippedRestart = 0;
        int skippedInvalid = 0;
        List<String> messages = new ArrayList<String>();
        if (entries != null) {
            for (AppConfigEntry entry : entries) {
                if (entry.scope() != AppConfigEntry.Scope.ENV || !LEVEL_KEY.equals(entry.key())) {
                    continue;
                }
                if (entry.restartRequired()) {
                    skippedRestart++;
                    messages.add("ENV/" + loggerLabel(entry) + "." + LEVEL_KEY + " = " + entry.value()
                            + " 标了 RestartRequired=1：不热更，重启后生效");
                    continue;
                }
                String level = entry.value().trim().toUpperCase(Locale.ROOT);
                if (!LEVELS.contains(level)) {
                    String problem = "ENV/" + loggerLabel(entry) + "." + LEVEL_KEY + " 的值「" + entry.value()
                            + "」不是合法日志级别（允许：" + String.join("/", LEVELS.stream().sorted().toList()) + "）";
                    if (failFast) {
                        throw new IllegalArgumentException(problem);
                    }
                    skippedInvalid++;
                    messages.add(problem + "：保留当前级别");
                    continue;
                }
                setter.setLevel(entry.group(), level);
                applied++;
            }
        }
        return new Result(applied, skippedRestart, skippedInvalid, List.copyOf(messages));
    }

    /** 日志里的可读标识；根 logger 写成 {@code <root>}。 */
    private static String loggerLabel(AppConfigEntry entry) {
        return entry.group().isEmpty() ? "<root>" : entry.group();
    }
}
