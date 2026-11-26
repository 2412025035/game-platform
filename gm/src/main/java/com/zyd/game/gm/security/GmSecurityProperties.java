package com.zyd.game.gm.security;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 操作员表：谁可以进 GM、以什么角色进。
 *
 * <p><b>配置键</b>：{@code gm.security.operators[*].{username,password,roles}}。
 * 示例见 {@code application.yml} 的注释块与 {@code gm/README.md}。
 *
 * <p><b>为什么口令只收摘要</b>：{@code password} 必须是带编码前缀的摘要
 * （例如 {@code {bcrypt}$2a$...}），明文会在启动校验阶段被拒。
 * 理由不是洁癖 —— 配置会进部署包、进备份、进日志粘贴，明文一旦写进去就等于泄漏，
 * 而摘要即使泄漏也只是一份不能直接使用的材料。
 * 生成方式（发布件是 fat jar，必须走 {@code PropertiesLauncher}）见 {@code gm/README.md} 的
 * 「生成口令摘要」一节；入口类 {@code com.zyd.game.gm.tools.GmPasswordHash}。
 *
 * <p><b>为什么是内存表而不是数据库</b>：第一步先把「认证 + 角色 + 拒绝路径」跑通并测到，
 * 操作员的增删改与审计一起放到管理库那一版。当前形态的失效条件很明确：
 * 需要自助改密、需要按环境/区服细分权限时，就必须迁到库表，不能在这里继续加字段。
 *
 * <p><b>不可变</b>：启动期绑定一次，运行期不刷新 —— 改操作员需要重启并留一条变更记录。
 *
 * @param operators 操作员列表；为空时进程拒绝启动（见 {@link GmSecurityConfig}）
 */
@ConfigurationProperties("gm.security")
public record GmSecurityProperties(List<Operator> operators) {

    /**
     * 单个操作员。
     *
     * @param username 登录名；不允许为空或重复（重复会让「谁做的」这个问题没有答案）
     * @param password 带编码前缀的口令摘要，不接受明文
     * @param roles    角色名，不带 {@code ROLE_} 前缀（框架会自动补，写成 {@code ROLE_X} 会变成两个前缀）
     */
    public record Operator(String username, String password, List<String> roles) {
    }

    /**
     * 允许的操作员数量上限。
     *
     * <p>内存表不是用户系统：它没有分页、没有禁用状态、没有变更审计。
     * 超过这个数量说明这里已经承担了它不该承担的事，应该迁到库表，
     * 而不是把上限调大继续用。
     */
    public static final int MAX_OPERATORS = 20;
}
