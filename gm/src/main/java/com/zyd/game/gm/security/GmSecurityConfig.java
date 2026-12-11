package com.zyd.game.gm.security;

import java.time.Duration;
import java.util.List;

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
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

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
 *
 * <p><b>跨域</b>：前端（{@code gm-web}）是独立部署件，页面不再由本进程托管。
 * 因此这里没有「页面外壳要求 GM_VIEWER 以便浏览器弹口令框」那条规则 ——
 * 那条规则的前提是浏览器直接导航到本进程；现在凭据由前端登录表单收集并按请求头发送。
 * 跨域来源必须由 {@code gm.security.cors.allowed-origins} 显式列出（见
 * {@link GmSecurityProperties.Cors}），默认一个都不放行。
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

    /**
     * 跨域策略：只放行配置里列出的来源，且允许携带凭据。
     *
     * <p><b>bean 名必须是 {@code corsConfigurationSource}</b>（2026-11-30 实测）：
     * Spring Security 7.2 的 {@code CorsConfigurer} 只按名字找这个 bean
     * （{@code containsBeanDefinition("corsConfigurationSource")}），找不到就退回 MVC 的
     * {@code HandlerMappingIntrospector}；而本应用没有 MVC CORS 配置，于是 {@code cors()} 静默
     * 变成空操作 —— 现象是「预检没有 ACAO 头、未登记来源照样 200」，日志里却打印着
     * 「允许的跨域来源 [...]」。改名成别的（例如 {@code gmCorsConfigurationSource}）就是这个坑。
     *
     * <p><b>为什么不是「配了才注册 bean」</b>：显式注册一个「空来源列表」的配置，
     * 跨域请求一律被拒、同源（无 Origin 头）不受影响，行为是确定的，排查时只需看这一个 bean。
     *
     * <p><b>为什么允许 Authorization 头</b>：前端按请求头发 Basic 凭据，这是非简单头，
     * 浏览器会先发预检；不列它，所有接口在跨域部署下都会卡在预检。
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(GmSecurityProperties properties) {
        List<String> origins = properties.cors().allowedOrigins();
        CorsConfiguration config = new CorsConfiguration();
        if (origins.isEmpty()) {
            log.info("<GmSecurity> 未配置跨域来源（gm.security.cors.allowed-origins）：只接受同源 / 反向代理访问");
        } else {
            config.setAllowedOrigins(origins);
            config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
            config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept"));
            // 只读接口不额外暴露响应头；需要读自定义头（例如重试提示）时在这里加。
            config.setExposedHeaders(List.of());
            // 带凭据：来源已经显式列出，所以这里不是通配。前端 fetch 也用 credentials: include。
            config.setAllowCredentials(true);
            config.setMaxAge(Duration.ofMinutes(30));
            log.info("<GmSecurity> 允许的跨域来源 origins={}", origins);
        }
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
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
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 跨域预检不带凭据，必须放行：否则浏览器根本发不出真正的请求。
                        // 真正的来源校验在 CORS 层（见 corsConfigurationSource），这里只是别拦 OPTIONS。
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // 健康探针不带凭据：部署侧要能在没有口令的环境里判断进程活没活。
                        // 它只回 status（show-details=never），不泄漏拓扑。
                        .requestMatchers("/actuator/health").permitAll()
                        // 错误转发要放行，否则真实的 500 会被翻译成 403，排查方向会被带偏。
                        .requestMatchers("/error").permitAll()
                        // 发放（写）必须单独声明：放在 /api/** 之后就会被「只读角色也能写」盖掉。
                        // 顺序在这里有意义 —— 先匹配到的规则生效。
                        // 2026-12-11 修正：原来整条路径（不分方法）都要求 GM_OPERATOR，结果纯只读的
                        // GM_VIEWER 连「查一条发放推进到哪了」都做不到 —— 而那正是运维看「有没有卡住」
                        // 的入口。按方法拆开：POST（受理 / 重试）是写，GET（查结果 / 列表）是读。
                        .requestMatchers(HttpMethod.POST, "/api/gm/item-commands", "/api/gm/item-commands/**")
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
                        // 参数一键发布是写（2026-12-09）：写的是 base（永久生效），
                        // 必须 GM_OPERATOR；GET 不存在这条路径，所以不会挡到读。
                        .requestMatchers(HttpMethod.POST, "/api/gm/config-params/**")
                        .hasRole(ROLE_OPERATOR)
                        // 读表刷库（2026-12-10）：整表替换物理表，不可逆 —— 必须 GM_OPERATOR。
                        .requestMatchers(HttpMethod.POST, "/api/gm/table-reload", "/api/gm/table-reload/**")
                        .hasRole(ROLE_OPERATOR)
                        // 通用配置（2026-12-10）：ENV/BIZ 直接改值，写必须 GM_OPERATOR。
                        // GET 走下面那条只读规则（列表也要能看）。
                        .requestMatchers(HttpMethod.PUT, "/api/gm/app-config/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.DELETE, "/api/gm/app-config/**")
                        .hasRole(ROLE_OPERATOR)
                        // 内容表上传是写操作：它会把一份快照存进服务器并给出「reload_tables」命令。
                        // 只读角色能传文件等于能安排一次线上替换，权限必须抬到 GM_OPERATOR。
                        .requestMatchers(HttpMethod.POST, "/api/gm/config-tables", "/api/gm/config-tables/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers("/api/**").hasRole(ROLE_VIEWER)
                        .anyRequest().denyAll())
                .httpBasic(Customizer.withDefaults());
        return http.build();
    }
}
