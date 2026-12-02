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
 * @param skipPaths 不记录审计的路径前缀；默认只有健康探针（见 {@link #DEFAULT_SKIP_PATHS}）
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
     * <p><b>为什么只剩健康探针</b>（2026-11-30 前后端拆分后）：页面与静态资源不再由本进程托管
     * （前端是独立部署件 {@code gm-web}），所以「一次刷新多两行 {@code /assets/*}」的前提消失了。
     * 现在到达本进程的请求都是接口调用，每一条都携带「谁做了什么」，不该再跳过。
     *
     * <p><b>「有人打开了管理端」这条信号去哪了</b>：拆出去以后本进程看不到页面加载，
     * 取而代之的是第一条 API 调用（通常是 {@code GET /api/gm/info}）—— 它同样落在审计里。
     * 若将来需要精确的「打开次数」，那是前端侧埋点的事，不是这里加一条跳过规则能得到的。
     *
     * <p>注意这里按<b>前缀</b>匹配（{@link com.zyd.game.gm.audit.AuditFilter#shouldNotFilter}），
     * 所以不能加 {@code "/"} —— 那会把所有路径都跳过。
     */
    public static final List<String> DEFAULT_SKIP_PATHS = List.of("/actuator/health");

    public GmAuditProperties {
        skipPaths = (skipPaths == null || skipPaths.isEmpty()) ? DEFAULT_SKIP_PATHS : List.copyOf(skipPaths);
    }
}
