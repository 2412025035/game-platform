package com.zyd.game.gm.audit;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 审计配置（{@code gm.audit}）。
 *
 * <p><b>为什么 {@code enabled} 默认开启</b>：审计的价值来自「一直在记」。
 * 一个默认关闭、需要显式打开的开关，在真实部署里往往从来没被打开过，
 * 而出事之后才发现 —— 那时已经补不回来了。所以默认写 {@code true}，
 * 关掉必须是显式动作，并且启动日志会留一条 WARN。
 *
 * <p><b>为什么关掉允许但很难看</b>：本地开发与单元测试不需要数据库。
 * 但生产上关审计等于放弃追责能力，所以 {@link #enabled} 的注释与 README 都要写明这一点，
 * 不能只是「有个开关」。
 *
 * @param enabled   是否记录审计；默认 {@code true}
 * @param skipPaths 不记录审计的路径前缀；默认是健康探针与前端静态资源
 *                  （见 {@link #DEFAULT_SKIP_PATHS}）
 * @param jdbc      管理库连接信息；{@code enabled=true} 时必填
 */
@ConfigurationProperties("gm.audit")
public record GmAuditProperties(boolean enabled, List<String> skipPaths, Jdbc jdbc) {

    /**
     * 管理库连接参数。
     *
     * <p><b>口令不进仓库</b>：{@code password} 由部署方通过环境变量注入
     * （见 {@code application.yml} 里的占位符）。这条是红线，不是建议。
     *
     * @param url      JDBC URL（必填）
     * @param username 用户名
     * @param password 口令
     * @param driver   驱动类名；为空时按 URL 自动发现。
     *                 仓库不声明 GPL 的 MySQL 驱动，由部署方放进发行根（见 db/README.md）
     */
    public record Jdbc(String url, String username, String password, String driver) {
    }

    /**
     * 默认不记审计的路径前缀。
     *
     * <p><b>为什么把静态资源排除</b>（2026-11-27 加界面后实测）：页面每次加载都会请求
     * {@code /assets/index-*.js} 与 {@code .css}，不排除的话审计表里每次刷新多两行，
     * 而它们不携带任何「谁做了什么」的信息 —— 审计是证据，不能被噪音淹掉。
     *
     * <p><b>为什么 {@code /} 不排除</b>：它代表「有人打开了管理端」，是唯一能看出
     * 「谁在用这个后台」的信号；排除它就等于放弃这条线索。它一次加载只有一行，不是噪音。
     *
     * <p>注意这里按<b>前缀</b>匹配（{@link com.zyd.game.gm.audit.AuditFilter#shouldNotFilter}），
     * 所以不能加 {@code "/"} —— 那会把所有路径都跳过。
     */
    public static final List<String> DEFAULT_SKIP_PATHS =
            List.of("/actuator/health", "/assets/", "/index.html", "/favicon.ico");

    public GmAuditProperties {
        skipPaths = (skipPaths == null || skipPaths.isEmpty()) ? DEFAULT_SKIP_PATHS : List.copyOf(skipPaths);
    }
}
