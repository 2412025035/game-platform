package com.zyd.game.gm.configparam;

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
 * 运营参数的管理端接口（{@code /api/gm/config-params}）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /}（可选 {@code ?table=}）</td><td>{@code GM_VIEWER}</td>
 *     <td>列出参数：base → 覆盖 → 谁 / 为什么 / 已生效多久</td></tr>
 * <tr><td>PUT</td><td>{@code /{table}/{key}}</td><td>{@code GM_OPERATOR}</td><td>设置覆盖（长期生效）</td></tr>
 * <tr><td>DELETE</td><td>{@code /{table}/{key}}</td><td>{@code GM_OPERATOR}</td><td>撤销覆盖</td></tr>
 * </table>
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.params.enabled=false}（默认）时本类不注册，
 * 访问得到 404 —— 那表示「这个部署没开参数管理」，不是路径写错。
 *
 * <p><b>失败映射</b>：白名单拒绝 → <b>403</b>（不是 400：请求本身没错，是这个键不该由 GM 改）；
 * 参数非法（值缺失、原因过长）→ <b>400</b>；
 * 撤销一个本来没有覆盖的键 → <b>404</b>（幂等但要让操作员知道「没改到」）。
 *
 * <p><b>没有到期时刻</b>（2026-12-10）：覆盖长期生效，只有 DELETE 才结束它。
 * 「临时覆盖」被删的理由见 {@code ConfigParamOverride} 的类注释。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/config-params")
@ConditionalOnProperty(name = "gm.params.enabled", havingValue = "true")
public class GmConfigParamController {

    private final GmConfigParamService service;

    public GmConfigParamController(GmConfigParamService service) {
        this.service = service;
    }

    /**
     * 列出参数。
     *
     * @param table 只看某张表；省略 = 全部
     * @return 按 {@code (表, 键)} 升序
     */
    @GetMapping
    public List<GmConfigParamView> list(@RequestParam(name = "table", required = false) String table) {
        return service.list(table);
    }

    /**
     * 设置（或替换）一条覆盖。<b>覆盖长期生效</b>，只有 `DELETE` 才结束它。
     *
     * @param table          配置表逻辑名
     * @param key            参数键
     * @param request        覆盖值 / 原因
     * @param authentication 当前认证（操作员由它产生）
     * @return 写完之后库里生效的视图
     */
    @PutMapping("/{table}/{key}")
    public GmConfigParamView override(
            @PathVariable("table") String table,
            @PathVariable("key") String key,
            @RequestBody(required = false) GmConfigParamRequest request,
            Authentication authentication) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（至少要有 value）");
        }
        return service.override(requireOperator(authentication), table, key,
                request.value(), request.reason());
    }

    /**
     * 撤销一条覆盖（置 {@code IsActive=0}，不删行）。
     *
     * @param table 配置表逻辑名
     * @param key   参数键
     * @return 撤销之后库里生效的视图（应回到 base）
     */
    @DeleteMapping("/{table}/{key}")
    public GmConfigParamView revoke(
            @PathVariable("table") String table, @PathVariable("key") String key) {
        return service.revoke(table, key);
    }

    /** 该键不允许热改 → 403，并说明「它由导出管，要改就得发版」。 */
    @ExceptionHandler(HotfixNotAllowedException.class)
    public ResponseEntity<Map<String, String>> notAllowed(HotfixNotAllowedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("reason", "HOTFIX_NOT_ALLOWED", "message", e.getMessage()));
    }

    /** 没有生效覆盖可撤销 → 404（幂等，但要让操作员知道「没改到」）。 */
    @ExceptionHandler(NoActiveOverrideException.class)
    public ResponseEntity<Map<String, String>> nothingToRevoke(NoActiveOverrideException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("reason", "NO_ACTIVE_OVERRIDE", "message", e.getMessage()));
    }

    /** 参数非法 → 400（此时一个字节都没有落库）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("reason", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    /**
     * 操作员必须来自认证会话。
     *
     * <p>匿名认证的 {@code isAuthenticated()} 也是 true，所以要单独判 —— 否则匿名访问会被记成
     * 「一个叫 anonymousUser 的操作员」，之后按操作员追责会凭空多出一个账号。
     */
    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "改参数必须由已认证的操作员发起（操作员进覆盖表，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
