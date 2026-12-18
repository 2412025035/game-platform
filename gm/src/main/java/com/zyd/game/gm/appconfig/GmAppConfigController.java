package com.zyd.game.gm.appconfig;

import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 通用配置的管理端接口（{@code /api/gm/app-config}）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /}（可选 {@code ?scope=&group=}）</td><td>{@code GM_VIEWER}</td>
 *     <td>列出配置：值 / 类型 / 是否需重启 / 谁改的 / 为什么 / 已生效多久 / 当前版本号</td></tr>
 * <tr><td>PUT</td><td>{@code /{scope}/{group}/{key}}</td><td>{@code GM_OPERATOR}</td>
 *     <td>设置配置（不存在则插入）；值按类型校验</td></tr>
 * <tr><td>DELETE</td><td>{@code /{scope}/{group}/{key}}</td><td>{@code GM_OPERATOR}</td>
 *     <td>删掉该键（= 不存在，读它的代码回到默认值）</td></tr>
 * </table>
 *
 * <h2>两类 Scope 的区别（页面上要显示）</h2>
 * {@code ENV} = 环境配置（启动期读，{@code restartRequired=true} 的键改了要重启）；
 * {@code BIZ} = 业务通用配置（周期刷新 30 秒 + 通知即时刷新）。
 * 定稿与硬边界见 {@code game-platform/docs/reference/config-strategy.md} §9.3。
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.app-config.enabled=false}（默认）时本类不注册，
 * 访问得到 404 —— 那表示「这个部署没开通用配置管理」，不是路径写错。
 *
 * <h2>失败映射</h2>
 * <ul>
 * <li>键不在白名单 → <b>403</b>（请求没错，是这个键不该由 GM 改）；</li>
 * <li>参数非法（Scope/类型/值不符合类型）→ <b>400</b>（一个字节都没写）；</li>
 * <li>删一个本来没有的键 → <b>404</b>（幂等，但要让操作员知道「没改到」）。</li>
 * </ul>
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/app-config")
@ConditionalOnProperty(name = "gm.app-config.enabled", havingValue = "true")
public class GmAppConfigController {

    private final GmAppConfigService service;

    public GmAppConfigController(GmAppConfigService service) {
        this.service = service;
    }

    /**
     * 列出配置。
     *
     * @param scope 只看某一类（ENV / BIZ）；省略 = 两类都返回
     * @param group 只看某个命名空间；省略 = 全部
     * @return 配置列表 + 环境 + 版本号（版本号用于与游戏服对账）
     */
    @GetMapping
    public Map<String, Object> list(@RequestParam(name = "scope", required = false) String scope,
                                    @RequestParam(name = "group", required = false) String group) {
        List<GmAppConfigView> entries = service.list(scope, group);
        return Map.of(
                "env", service.env(),
                "version", service.version(),
                "entries", entries);
    }

    /**
     * 设置一条配置。
     *
     * @param scope           {@code ENV} 或 {@code BIZ}
     * @param group           命名空间（{@code _} 表示全局/空串）
     * @param key             键
     * @param request         值 / 类型 / 是否需重启 / 原因
     * @param authentication  当前认证（操作员由它产生）
     * @return 写完之后库里那一行
     */
    @PutMapping("/{scope}/{group}/{key}")
    public GmAppConfigView put(
            @PathVariable("scope") String scope,
            @PathVariable("group") String group,
            @PathVariable("key") String key,
            @RequestBody(required = false) GmAppConfigRequest request,
            Authentication authentication) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（至少要有 value）");
        }
        return service.put(requireOperator(authentication), scope, globalToEmpty(group), key,
                request.value(), request.type(), request.restartRequired(), request.reason());
    }

    /**
     * 删掉一条配置。
     *
     * @param scope          {@code ENV} 或 {@code BIZ}
     * @param group          命名空间（{@code _} 表示全局/空串）
     * @param key            键
     * @param request        只取 reason（可空）
     * @param authentication 当前认证
     * @return 删除之前那一行
     */
    @DeleteMapping("/{scope}/{group}/{key}")
    public GmAppConfigView delete(
            @PathVariable("scope") String scope,
            @PathVariable("group") String group,
            @PathVariable("key") String key,
            @RequestBody(required = false) GmAppConfigRequest request,
            Authentication authentication) {
        return service.delete(requireOperator(authentication), scope, globalToEmpty(group), key,
                request == null ? "" : request.reason());
    }

    /** 该键不允许改 → 403，并说明「它由导出管，或不在白名单」。 */
    @ExceptionHandler(GmAppConfigNotAllowedException.class)
    public ResponseEntity<Map<String, String>> notAllowed(GmAppConfigNotAllowedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("reason", "NOT_WRITABLE", "message", e.getMessage()));
    }

    /** 没有值可删 → 404（幂等，但要让操作员知道「没改到」）。 */
    @ExceptionHandler(GmAppConfigNotFound.class)
    public ResponseEntity<Map<String, String>> notFound(GmAppConfigNotFound e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("reason", "APP_CONFIG_NOT_FOUND", "message", e.getMessage()));
    }

    /** 参数非法（Scope / 类型 / 值不符合类型）→ 400（此时一个字节都没写）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("reason", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    /**
     * 路径里的 {@code _} 表示「全局（空命名空间）」。
     *
     * <p>为什么要这个约定：Spring 的 {@code @PathVariable} 匹配不到空段，
     * 而全局配置的 GroupName 就是空串。用 {@code _} 而不是 {@code all} 之类的词，
     * 是因为它看起来就是「占位符」而不是一个真实分组名。
     */
    private static String globalToEmpty(String group) {
        return "_".equals(group) ? "" : group;
    }

    /**
     * 操作员必须来自认证会话。
     *
     * <p>匿名认证的 {@code isAuthenticated()} 也是 true，所以要单独判 ——
     * 否则匿名访问会被记成「一个叫 anonymousUser 的操作员」，而那份记录正是追责依据。
     */
    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "改配置必须由已认证的操作员发起（操作员进配置行与变更记录，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
