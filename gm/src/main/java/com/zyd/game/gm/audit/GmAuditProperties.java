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
 * @param skipPaths 不记录审计的路径前缀；默认只有健康探针。
 *                  健康探针由部署系统高频调用，记进去只会把真正的信号淹掉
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

    /** 默认跳过路径：健康探针。 */
    public static final List<String> DEFAULT_SKIP_PATHS = List.of("/actuator/health");

    public GmAuditProperties {
        skipPaths = (skipPaths == null || skipPaths.isEmpty()) ? DEFAULT_SKIP_PATHS : List.copyOf(skipPaths);
    }
}
