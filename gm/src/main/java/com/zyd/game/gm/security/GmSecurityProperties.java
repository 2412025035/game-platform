package com.zyd.game.gm.security;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 操作员表：谁可以进 GM、以什么角色进。
 *
 * <p><b>配置键</b>：{@code gm.security.operators[*].{username,password,roles,scope}}
 * 与 {@code gm.security.cors.allowed-origins}。
 * 示例见 {@code application.yml} 的注释块与 {@code gm/docs/frontend-and-config.md} 的「配置键」。
 *
 * <p><b>{@code scope} 是什么</b>：把「这个操作员能发哪些物品」从全局 {@code GM_OPERATOR}
 * 收窄成白名单（{@link ItemScope}）。不配 = 不限制（与「加密能力默认关闭」同一个取舍：
 * 升级一次部署不该因为少配一个键就不能用）。配了就必须生效 ——
 * 拒绝发生在 GM 端、受理之前，见 {@code GmItemScopePolicy}。
 *
 * <p><b>为什么口令只收摘要</b>：{@code password} 必须是带编码前缀的摘要
 * （例如 {@code {bcrypt}$2a$...}），明文会在启动校验阶段被拒。
 * 理由不是洁癖 —— 配置会进部署包、进备份、进日志粘贴，明文一旦写进去就等于泄漏，
 * 而摘要即使泄漏也只是一份不能直接使用的材料。
 * 生成方式（发布件是 fat jar，必须走 {@code PropertiesLauncher}）见 {@code gm/docs/status-and-deploy.md} 的
 * 「生成口令摘要」一节；入口类 {@code com.zyd.game.gm.tools.GmPasswordHash}。
 *
 * <p><b>为什么是内存表而不是数据库</b>：第一步先把「认证 + 角色 + 拒绝路径」跑通并测到，
 * 操作员的增删改与审计一起放到管理库那一版。当前形态的失效条件很明确：
 * 需要自助改密、需要按环境/区服细分权限时，就必须迁到库表，不能在这里继续加字段。
 *
 * <p><b>不可变</b>：启动期绑定一次，运行期不刷新 —— 改操作员需要重启并留一条变更记录。
 *
 * @param operators 操作员列表；为空时进程拒绝启动（见 {@link GmSecurityConfig}）
 * @param cors      跨域来源白名单；前端（gm-web）独立部署时必配，缺省只接受同源
 */
@ConfigurationProperties("gm.security")
public record GmSecurityProperties(List<Operator> operators, Cors cors) {

    public GmSecurityProperties {
        cors = cors == null ? Cors.NONE : cors;
    }

    /**
     * <b>允许跨域访问本后端的来源</b>（{@code gm.security.cors.allowed-origins}）。
     *
     * <p><b>为什么默认空</b>：管理端的默认姿态是「只监听回环、只接受同源 / 反向代理」。
     * 跨域放行等于把「哪些站点能拿着操作员凭据打这个后端」写进配置，它必须是显式动作 ——
     * 与「加密能力默认关闭」同一个取舍：升级一次部署不该因为少配一个键就放宽边界。
     *
     * <p><b>不能写 {@code *}</b>：这里按「带凭据的跨域」处理（{@code Allow-Credentials: true}），
     * 通配来源在规范里就是无效的。要写完整来源（协议 + 主机 + 端口，不含路径）。
     *
     * <p><b>空串要滤掉</b>：环境变量占位符 {@code ${GM_CORS_ALLOWED_ORIGINS:}} 在没配时
     * 会绑定出一个空字符串元素，直接交给 CORS 校验会让「没配」变成「配了一个非法来源」。
     *
     * @param allowedOrigins 允许的前端来源；空 = 不放行任何跨域请求（同源不受影响）
     */
    public record Cors(List<String> allowedOrigins) {

        /** 不放行跨域（默认值，供代码里显式表达「只接受同源」）。 */
        public static final Cors NONE = new Cors(List.of());

        public Cors {
            allowedOrigins = allowedOrigins == null ? List.of() : allowedOrigins.stream()
                    .filter(origin -> origin != null && !origin.isBlank())
                    .map(String::trim)
                    .toList();
        }
    }

    /**
     * 单个操作员。
     *
     * <p><b>只有一个构造器（record 规范构造器）</b>：Spring Boot 绑定
     * {@code gm.security.operators[i].*} 时按规范构造器做「按名绑定」；
     * 多加一个便捷构造器会让它认不出该怎么构造，报
     * {@code The elements [gm.security.operators[0].username, ...] were left unbound}
     * —— 报错点在「绑定」，看起来像配置写错了（2026-11-30 实测踩到）。
     *
     * @param username 登录名；不允许为空或重复（重复会让「谁做的」这个问题没有答案）
     * @param password 带编码前缀的口令摘要，不接受明文
     * @param roles    角色名，不带 {@code ROLE_} 前缀（框架会自动补，写成 {@code ROLE_X} 会变成两个前缀）
     * @param scope    物品发放范围；{@code null} 视同 {@link ItemScope#UNRESTRICTED}
     */
    public record Operator(String username, String password, List<String> roles, ItemScope scope) {

        public Operator {
            // 不配 scope = 不限制（与「加密能力默认关闭」同一取舍：少配一个键不该让进程起不来）。
            scope = scope == null ? ItemScope.UNRESTRICTED : scope;
        }
    }

    /**
     * <b>物品发放范围</b>：谁能发什么、能管哪些区。
     *
     * <p>三个维度各自独立生效：{@code itemTypes} 非空就限制种类，{@code defineIds} 非空就限制定义 id，
     * {@code zoneIds} 非空就限制目标玩家所属的<b>原始区服</b>；全部为空（或整个 {@code scope} 不配）= 不限制。
     *
     * <p><b>为什么是「白名单」而不是「黑名单」</b>：黑名单只能挡住已知的东西，
     * 而运营最常做的事是「新加一个道具」—— 新道具默认变成可发，正是要避免的方向。
     *
     * <p><b>{@code zoneIds} 按原始区号，不按合服单元</b>：玩家 id 的前缀是<b>注册时的区号</b>，
     * 合服后不变（见 {@code com.zyd.game.misc.zone.ZoneUserIdCodec}）。若按合服单元配置，
     * 每次合服都要改一遍授权，而漏改的表现是「合服后某个操作员突然越权、或突然什么都发不出」。
     *
     * @param itemTypes 允许的物品种类（{@code currency} / {@code prop} …）；空 = 不限
     * @param defineIds 允许的定义 id；空 = 不限
     * @param zoneIds   允许的原始区号；空 = 不限
     */
    public record ItemScope(List<String> itemTypes, List<Integer> defineIds, List<Integer> zoneIds) {

        /** 不限范围（供代码里显式表达「这个操作员可以发任何物品、任何区」）。 */
        public static final ItemScope UNRESTRICTED = new ItemScope(List.of(), List.of(), List.of());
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
