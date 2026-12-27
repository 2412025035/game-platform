package com.zyd.game.gm.security;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.zyd.game.gm.audit.AuditFilter;

import jakarta.servlet.http.HttpServletResponse;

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
 * <p><b>会话与 CSRF（2026-12-14 起）</b>：表单登录（{@code POST /api/gm/login}）+ 有状态会话，
 * 因此 CSRF 防护是<b>开启</b>的：令牌放在非 HttpOnly 的 {@code XSRF-TOKEN} cookie 里，
 * 前端读取后按 {@code X-XSRF-TOKEN} 头回传。两者必须同时存在 —— 有 cookie 凭据却没有 CSRF，
 * 或开了 CSRF 却仍用无状态 Basic，都是半套配置。Basic 认证已移除（脚本也走登录接口）。
 *
 * <p><b>跨域</b>：前端（{@code gm-web}）是独立部署件，页面不再由本进程托管。
 * 生产建议走同源反向代理（开发期用 Vite 代理），这样会话 cookie 用默认的
 * {@code SameSite=Lax} 即可；确实要跨站携带会话时，必须 HTTPS 并显式配置
 * {@code SameSite=None; Secure}，不在代码里默认放宽。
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

    /**
     * 审批角色：能批准 / 否决他人发起的物品写操作。
     *
     * <p><b>为什么与 {@code GM_OPERATOR} 分开</b>：双人控制的意义在于「发起」与「批准」
     * 不是同一个人。把审批塞进操作员角色，等于谁都能自己批自己（代码里另外拦了
     * 「审批人 ≠ 发起人」，但角色分开让授权本身也更清楚）。
     */
    public static final String ROLE_APPROVER = "GM_APPROVER";

    /**
     * 规则管理角色：能整体替换审批阈值规则。
     *
     * <p><b>为什么单独一个角色</b>：关掉一条规则等于放宽双人控制，它的权限面
     * 与「发物品」「批物品」都不同；能批的人不应该同时能改「什么需要批」。
     */
    public static final String ROLE_RULE_ADMIN = "GM_RULE_ADMIN";

    /** CSRF 令牌的 cookie 名（Spring 的默认值）与前端回传用的头名。 */
    public static final String CSRF_COOKIE = "XSRF-TOKEN";
    public static final String CSRF_HEADER = "X-XSRF-TOKEN";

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
     * <p><b>为什么允许这些头</b>：前端发送 {@code Content-Type} 与 CSRF 头
     * （{@code X-XSRF-TOKEN}），两者都是非简单头，浏览器会先发预检；不列它们，
     * 所有写接口在跨域部署下都会卡在预检。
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
            config.setAllowedHeaders(List.of("Content-Type", "Accept", CSRF_HEADER));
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

    /**
     * CSRF 令牌仓库：cookie 里存令牌，且<b>非 HttpOnly</b>，前端才能读取它放进请求头。
     *
     * <p>非 HttpOnly 不是疏忽：双提交式防护的前提就是「脚本能读到令牌、别的站点读不到」。
     * 令牌本身不是凭据，真正起作用的是「攻击者无法读取本域 cookie」这条同源策略。
     */
    @Bean
    public CookieCsrfTokenRepository csrfTokenRepository() {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieName(CSRF_COOKIE);
        repository.setHeaderName(CSRF_HEADER);
        return repository;
    }

    @Bean
    public SecurityFilterChain gmFilterChain(HttpSecurity http, GmOperatorTable table,
                                            CookieCsrfTokenRepository csrfRepository,
                                            ObjectProvider<AuditFilter> auditFilter) throws Exception {
        // table 参数在这里不是为了使用它，而是为了让校验先于过滤链发生（见类注释）。
        AuditFilter audit = auditFilter.getIfAvailable();
        if (audit == null) {
            // 关掉审计必须是显式配置，所以这里留一条 WARN：出事后第一件要问的是
            // 「这段时间有没有记录」，答案要在启动日志里就能找到。
            log.warn("<GmSecurity> 审计已关闭（gm.audit.enabled=false）：本进程的请求不会留下操作记录");
        } else {
            // 放在 CSRF 与认证之前：这样失败登录（401）、CSRF 拒绝（403）也各留一行。
            // 若放在 UsernamePasswordAuthenticationFilter 之后，失败登录会直接
            // 由失败处理器返回，链不再往下走，而「连续失败」正是爆破信号，最该记。
            // 位置在 SecurityContextHolderFilter 之后，所以 finally 里仍读得到本次认证结果。
            http.addFilterBefore(audit, CsrfFilter.class);
        }
        http
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepository)
                        // 用不加掩码的 handler：JSON API 不把令牌渲染进 HTML，不存在
                        // BREACH 的前提；而前端从 cookie 读到的必须是原样令牌，才能与
                        // 请求头逐一比对（XOR 掩码方案下 cookie 值与可回传值不同）。
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                        // 登录前后换 session id：防会话固定（攻击者先塞一个已知 id）。
                        .sessionFixation(fixation -> fixation.changeSessionId()))
                .authorizeHttpRequests(auth -> auth
                        // 跨域预检不带凭据，必须放行：否则浏览器根本发不出真正的请求。
                        // 真正的来源校验在 CORS 层（见 corsConfigurationSource），这里只是别拦 OPTIONS。
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // 健康探针不带凭据：部署侧要能在没有口令的环境里判断进程活没活。
                        // 它只回 status（show-details=never），不泄漏拓扑。
                        .requestMatchers("/actuator/health").permitAll()
                        // 错误转发要放行，否则真实的 500 会被翻译成 403，排查方向会被带偏。
                        .requestMatchers("/error").permitAll()
                        // 登录/登出/取 CSRF 令牌是认证入口本身，不能要求已认证；
                        // 但 login 与 logout 仍是 POST，依旧受 CSRF 保护（防登录 CSRF）。
                        .requestMatchers(HttpMethod.GET, "/api/gm/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/gm/login", "/api/gm/logout").permitAll()
                        // 发放（写）必须单独声明：放在 /api/** 之后就会被「只读角色也能写」盖掉。
                        // 顺序在这里有意义 —— 先匹配到的规则生效。
                        // 2026-12-21：预览、确认、重试与旧入口拦截均明确要求 GM_OPERATOR；
                        // GET（查结果 / 列表）仍由只读角色访问。
                        // 审批（2026-12-15）：批准 / 否决是独立角色，且不能是发起人（代码里再判一次）。
                        // 必须放在 item-commands 的 POST 规则之前：先匹配到的规则生效。
                        .requestMatchers(HttpMethod.POST, "/api/gm/item-commands/*/approve",
                                "/api/gm/item-commands/*/reject",
                                "/api/gm/item-commands/approve-batch",
                                "/api/gm/item-commands/reject-batch")
                        .hasRole(ROLE_APPROVER)
                        .requestMatchers(HttpMethod.POST, "/api/gm/item-commands",
                                "/api/gm/item-commands/preview",
                                "/api/gm/item-commands/*/confirm",
                                "/api/gm/item-commands/*/retry")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.POST, "/api/gm/item-commands/**")
                        .hasRole(ROLE_OPERATOR)
                        // 规则维护：整体替换阈值规则是 GM_RULE_ADMIN；读与导出走只读规则。
                        .requestMatchers(HttpMethod.POST, "/api/gm/approval-rules/import")
                        .hasRole(ROLE_RULE_ADMIN)
                        // 邮件：发信与撤回是写（GM_OPERATOR），查询是读（走下面的只读规则）。
                        // 只按路径声明（不分方法）会把「查询」也抬成写权限，只读角色就看不到邮件了。
                        .requestMatchers(HttpMethod.POST, "/api/gm/mails", "/api/gm/mails/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.GET, "/api/gm/mails", "/api/gm/mails/**")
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
                        // 风控审核台（默认关闭，gm.risk.enabled=false 时路径 404）：
                        // 读走只读角色；处理线索、处置、白名单、登录拒绝都是写，必须 GM_OPERATOR。
                        // 按方法拆开，否则只读角色会连队列都看不到。
                        .requestMatchers(HttpMethod.POST, "/api/gm/risk/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers(HttpMethod.GET, "/api/gm/risk/**")
                        .hasRole(ROLE_VIEWER)
                        // 客户端资源发布（默认关闭，gm.asset-release.enabled=true 时才注册接口）：
                        // 提升是「放量 / 回滚」写操作，必须 GM_OPERATOR；读（矩阵/流水）走下面的只读规则。
                        .requestMatchers(HttpMethod.POST, "/api/gm/asset-release/promote")
                        .hasRole(ROLE_OPERATOR)
                        // 灰度看板回滚（S1 §3.4）：登录/资源维度的一键回滚都是写操作，必须 GM_OPERATOR；
                        // 看板读取（GET /api/gm/canary/dashboard）走下面的只读规则。
                        .requestMatchers(HttpMethod.POST, "/api/gm/canary/rollback/**")
                        .hasRole(ROLE_OPERATOR)
                        // 服务端统一发布状态机（M3 §3，默认关闭，gm.release.enabled=true 时才注册接口）：
                        // 推进/停止/回滚/紧急强切都是写操作，必须 GM_OPERATOR；读（列表/详情/审计）走只读规则。
                        .requestMatchers(HttpMethod.POST, "/api/gm/release/**")
                        .hasRole(ROLE_OPERATOR)
                        .requestMatchers("/api/**").hasRole(ROLE_VIEWER)
                        .anyRequest().denyAll())
                .formLogin(form -> form
                        .loginProcessingUrl("/api/gm/login")
                        .successHandler((request, response, authentication) ->
                                writeJson(response, HttpStatus.OK,
                                        Map.of("username", authentication.getName())))
                        .failureHandler((request, response, exception) ->
                                writeJson(response, HttpStatus.UNAUTHORIZED,
                                        Map.of("error", "UNAUTHENTICATED",
                                                "message", "用户名或口令错误")))
                        .permitAll())
                .logout(logout -> logout
                        .logoutUrl("/api/gm/logout")
                        .logoutSuccessHandler((request, response, authentication) ->
                                writeJson(response, HttpStatus.OK, Map.of("loggedOut", true)))
                        .invalidateHttpSession(true)
                        .deleteCookies("JSESSIONID")
                        .permitAll())
                // 未认证的 API 请求回 401 JSON，不重定向到登录页：前端是 SPA，重定向只会
                // 得到一个 200 的 HTML 页面，fetch 解析 JSON 时失败，提示变成「网络错误」。
                .exceptionHandling(handler -> handler
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                        // CSRF 校验先于授权，所以未登录的 POST 默认会得到 403，前端会误判成
                        // 「权限不足」而不再回登录页。这里按身份区分：匿名 → 401，已登录 → 403。
                        .accessDeniedHandler((request, response, exception) -> {
                            Authentication authentication =
                                    SecurityContextHolder.getContext().getAuthentication();
                            boolean anonymous = authentication == null
                                    || authentication instanceof AnonymousAuthenticationToken;
                            writeJson(response,
                                    anonymous ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN,
                                    anonymous
                                            ? Map.of("error", "UNAUTHENTICATED",
                                                    "message", "未登录或会话已失效")
                                            : Map.of("error", "FORBIDDEN", "message", "权限不足"));
                        }))
                // 不用「请求保存 → 登录后跳回原地址」：没有页面跳转，所有入口都是 JSON。
                .requestCache(AbstractHttpConfigurer::disable);
        return http.build();
    }

    private static void writeJson(HttpServletResponse response, HttpStatus status,
                                  Map<String, Object> body) throws java.io.IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        // 只回固定字段，不回异常细节：失败原因（用户不存在 / 口令错）不能区分。
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(entry.getKey()).append("\":");
            Object value = entry.getValue();
            if (value instanceof Boolean || value instanceof Number) {
                json.append(value);
            } else {
                json.append('"').append(String.valueOf(value)
                        .replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            }
        }
        response.getWriter().write(json.append('}').toString());
    }
}
