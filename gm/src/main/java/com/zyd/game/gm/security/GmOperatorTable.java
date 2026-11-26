package com.zyd.game.gm.security;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * 校验过的操作员表：把「配置能不能用」的判断从 Spring 装配里摘出来。
 *
 * <p><b>为什么要单独一个类型</b>：这些判断（缺配置、重名、明文口令、{@code {noop}}、角色为空）
 * 全是「配错就要拒绝启动」的分支，而它们一旦埋进 {@code @Bean} 方法里，
 * 就只能靠起整个上下文来测。抽出来之后每条拒绝路径都是纯函数断言，
 * 不需要端口、不需要 Security 过滤器链。
 *
 * <p><b>构造即校验</b>：{@link #from} 要么返回一个可用的表，要么抛
 * {@link IllegalStateException} 并指名是哪一条配置有问题。
 * 没有「部分可用」的中间态 —— 少一个操作员比多一个错操作员更难发现。
 *
 * <p><b>不可变</b>：构造后只读，请求之间共享。口令摘要在内存里常驻是
 * Basic 认证的固有代价（每次请求都要比对），不是这里额外复制出来的。
 *
 * @param users 已构造好的用户，交给 {@code InMemoryUserDetailsManager}
 * @param roles 全部出现过的角色名（只用于启动日志，让人一眼看出「这套配置能干什么」）
 */
public record GmOperatorTable(List<UserDetails> users, Set<String> roles) {

    /**
     * 校验并构造。
     *
     * @param properties 绑定自 {@code gm.security}
     * @return 可用的操作员表
     * @throws IllegalStateException 配置不可用时；消息里包含键名与修复办法，
     *                               因为这些异常只会出现在启动日志里，看见它的人往往不在现场
     */
    public static GmOperatorTable from(GmSecurityProperties properties) {
        List<GmSecurityProperties.Operator> operators =
                properties == null || properties.operators() == null ? List.of() : properties.operators();

        if (operators.isEmpty()) {
            throw new IllegalStateException(
                    "没有配置任何 GM 操作员（gm.security.operators）。管理端不提供「无认证」模式。"
                            + "先按 gm/README.md 的「生成口令摘要」生成 {bcrypt} 摘要，"
                            + "再按 application.yml 里的示例写入 gm.security.operators");
        }
        if (operators.size() > GmSecurityProperties.MAX_OPERATORS) {
            throw new IllegalStateException(
                    "gm.security.operators 数量 " + operators.size() + " 超过上限 "
                            + GmSecurityProperties.MAX_OPERATORS
                            + "；内存操作员表没有分页、禁用状态与变更审计，到这个量应当迁到管理库表");
        }

        Set<String> seen = new HashSet<>();
        Set<String> roles = new LinkedHashSet<>();
        List<UserDetails> users = new ArrayList<>(operators.size());
        for (GmSecurityProperties.Operator operator : operators) {
            String username = operator.username() == null ? "" : operator.username().trim();
            if (username.isEmpty()) {
                throw new IllegalStateException("gm.security.operators 里有一条缺少 username");
            }
            if (!seen.add(username)) {
                // 重名会让审计记录里的「谁做的」失去唯一性，比启动失败更难查。
                throw new IllegalStateException("gm.security.operators 里 username 重复：" + username);
            }
            String password = operator.password();
            if (password == null || !password.startsWith("{")) {
                throw new IllegalStateException(
                        "操作员 " + username + " 的 password 不是带编码前缀的摘要（应形如 {bcrypt}$2a$...）。"
                                + "明文会被拒绝：配置会进部署包、备份与日志粘贴。"
                                + "生成方式见 gm/README.md 的「生成口令摘要」");
            }
            if (password.startsWith("{noop}")) {
                // {noop} 是「把明文当摘要」。留着它等于配了个明文口令，而配置从外观上看
                // 「有前缀、像是编码过的」，比直接写明文更危险。
                throw new IllegalStateException(
                        "操作员 " + username + " 用了 {noop} 前缀（明文比较）。请改用 {bcrypt}，"
                                + "生成方式见 gm/README.md 的「生成口令摘要」");
            }
            List<String> operatorRoles = operator.roles() == null ? List.of() : operator.roles();
            if (operatorRoles.isEmpty()) {
                throw new IllegalStateException(
                        "操作员 " + username + " 没有任何角色。能登录却什么都看不到，通常是配置写漏了 roles；"
                                + "只读请配 GM_VIEWER");
            }
            for (String role : operatorRoles) {
                if (role == null || role.isBlank()) {
                    throw new IllegalStateException("操作员 " + username + " 的 roles 里有空值");
                }
                if (role.startsWith("ROLE_")) {
                    // 框架会再补一个 ROLE_ 前缀，写成 ROLE_X 实际得到 ROLE_ROLE_X，鉴权必然不通过。
                    throw new IllegalStateException(
                            "操作员 " + username + " 的角色 " + role + " 不要带 ROLE_ 前缀（框架会自动补）");
                }
                roles.add(role.trim());
            }
            users.add(User.withUsername(username)
                    .password(password)
                    .roles(operatorRoles.toArray(String[]::new))
                    .build());
        }
        return new GmOperatorTable(List.copyOf(users), Set.copyOf(roles));
    }
}
