package com.zyd.game.gm.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

import com.zyd.game.gm.audit.AuditFilter;

/**
 * 认证与授权装配。
 *
 * <p><b>fail-closed</b>：操作员表的校验发生在 {@link GmOperatorTable#from}，
 * 而 {@link #gmFilterChain} 显式依赖它 —— 这样「配置有问题」一定是<b>启动期</b>失败，
 * 不会出现「进程起来了、过滤链也建了、只是没人能用」这种半可用状态。
 * 触发条件：{@code java -jar gm.jar} 却没给 {@code gm.security.operators}；
 * 后果：启动失败，异常里指名缺哪个键与怎么生成摘要。
 *
 * <p><b>为什么默认拒绝一切</b>：{@code anyRequest().denyAll()} 而不是 {@code authenticated()}。
 * 前者要求「新接口必须显式声明谁能访问」，后者是「登录了就行」—— 后者在新增一条高权限接口时
 * 不会提醒任何人，前者会在联调时直接 403，逼出那次声明。
 *
 * <p><b>会话</b>：{@code STATELESS}。Basic 认证每次请求自带凭据，不需要会话；
 * 这也让 {@code csrf().disable()} 成为正确选择（没有 cookie，就没有浏览器自动携带的凭据）。
 * 接入表单登录时必须同时恢复 CSRF 并改回有状态会话 —— 这两件事是一起的，不能只改一半。
 */
@Configuration
@EnableConfigurationProperties(GmSecurityProperties.class)
public class GmSecurityConfig {

    /** 只读角色：能看用户、库存与配置，不能改任何东西。 */
    public static final String ROLE_VIEWER = "GM_VIEWER";

    /**
     * 写入角色：能发起物品发放（{@code /api/gm/item-commands}）。
     *
     * <p><b>为什么单开一个角色</b>：只读角色能改资产，「只读」这个名字就名不副实，
     * 而审计里也分不出「谁只会看、谁能发东西」。运维需要同时看到发放结果时，
     * 给同一个操作员配 {@code GM_VIEWER} + {@code GM_OPERATOR} 两个角色即可。
     */
    public static final String ROLE_OPERATOR = "GM_OPERATOR";

    private static final Logger log = LoggerFactory.getLogger(GmSecurityConfig.class);

    @Bean
    public PasswordEncoder passwordEncoder() {
        // Delegating 编码器保留 {bcrypt} 这类前缀：将来换算法或调强度时旧摘要仍可校验，
        // 不需要一次性重设所有人的口令。
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    public GmOperatorTable gmOperatorTable(GmSecurityProperties properties) {
        GmOperatorTable table = GmOperatorTable.from(properties);
        log.info("<GmSecurity> 操作员装载完成 count={} roles={}", table.users().size(), table.roles());
        return table;
    }

    @Bean
    public UserDetailsService userDetailsService(GmOperatorTable table) {
        return new InMemoryUserDetailsManager(table.users());
    }

    @Bean
    public SecurityFilterChain gmFilterChain(HttpSecurity http, GmOperatorTable table,
                                            ObjectProvider<AuditFilter> auditFilter) throws Exception {
        // table 参数在这里不是为了使用它，而是为了让校验先于过滤链发生（见类注释）。
        AuditFilter audit = auditFilter.getIfAvailable();
        if (audit == null) {
            // 关掉审计必须是显式配置，所以这里留一条 WARN：出事后第一件要问的是
            // 「这段时间有没有记录」，答案要在启动日志里就能找到。
            log.warn("<GmSecurity> 审计已关闭（gm.audit.enabled=false）：本进程的请求不会留下操作记录");
        } else {
            // 必须在 Basic 认证之前：放在之后会漏掉口令错误的 401（BasicAuthenticationFilter
            // 直接 commence 并返回，链不再往下走），而错误口令的连续 401 正是「爆破」信号。
            // 实测（platform-results/2026-11-25_gm03-audit/）：挪到之后，错误口令那次请求
            // 在审计表里是 0 行；无凭据的 401 不受影响（它由更下游的 AuthorizationFilter 产生）。
            http.addFilterBefore(audit, BasicAuthenticationFilter.class);
        }
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 健康探针不带凭据：部署侧要能在没有口令的环境里判断进程活没活。
                        // 它只回 status（show-details=never），不泄漏拓扑。
                        .requestMatchers("/actuator/health").permitAll()
                        // 错误转发要放行，否则真实的 500 会被翻译成 403，排查方向会被带偏。
                        .requestMatchers("/error").permitAll()
                        // 页面外壳（Vue 构建产物）也要求只读角色：**导航到 / 时浏览器才会弹 Basic 口令框**。
                        // 若把 / 设成 permitAll，页面能打开但每个 /api 调用都 401，而 fetch 的 401
                        // 不会触发口令框 —— 界面会一直显示「未授权」，用户不知道该怎么办。
                        .requestMatchers("/", "/index.html", "/assets/**", "/favicon.ico")
                        .hasRole(ROLE_VIEWER)
                        // 发放（写）必须单独声明：放在 /api/** 之后就会被「只读角色也能写」盖掉。
                        // 顺序在这里有意义 —— 先匹配到的规则生效。
                        .requestMatchers("/api/gm/item-commands", "/api/gm/item-commands/**")
                        .hasRole(ROLE_OPERATOR)
                        // 邮件：发信与撤回是写（GM_OPERATOR），查询是读（走下面的只读规则）。
                        // 只按路径声明（不分方法）会把「查询」也抬成写权限，只读角色就看不到邮件了。
                        .requestMatchers(HttpMethod.POST, "/api/gm/mails")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.POST, "/api/gm/mails/*/withdraw")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.GET, "/api/gm/mails", "/api/gm/mails/*")
                        .hasRole(ROLE_VIEWER)
                        // 运营参数的写同理：PUT / DELETE 要 GM_OPERATOR，GET 走下面的只读规则。
                        // 只按路径声明（不分方法）会把「读」也抬成写权限，只读角色就看不到参数了。
                        .requestMatchers(HttpMethod.PUT, "/api/gm/config-params/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.DELETE, "/api/gm/config-params/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers("/api/**").hasRole(ROLE_VIEWER)
                        .anyRequest().denyAll())
                .httpBasic(Customizer.withDefaults());
        return http.build();
    }
}
