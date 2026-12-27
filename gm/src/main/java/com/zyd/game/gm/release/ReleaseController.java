package com.zyd.game.gm.release;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 服务端统一发布状态机接口（M3 §3 / §4.4）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /api/gm/release}</td><td>{@code GM_VIEWER}</td><td>发布列表</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/release/{id}}</td><td>{@code GM_VIEWER}</td><td>详情 + 可执行动作 + 审计流水</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release}</td><td>{@code GM_OPERATOR}</td><td>创建发布（PREPARE）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/targets}</td><td>{@code GM_OPERATOR}</td><td>登记目标单元/分片（仅 PREPARE）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/canary}</td><td>{@code GM_OPERATOR}</td><td>PREPARE → CANARY</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/step}</td><td>{@code GM_OPERATOR}</td><td>进入下一档（5% → 25% → 50%）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/promote}</td><td>{@code GM_OPERATOR}</td><td>全量切到新组</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/complete}</td><td>{@code GM_OPERATOR}</td><td>发布完成（DONE）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/abort}</td><td>{@code GM_OPERATOR}</td><td>停止扩量（原因必填）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/rollback}</td><td>{@code GM_OPERATOR}</td><td>逆序指回旧组（原因必填）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/release/{id}/force-handoff}</td><td>{@code GM_OPERATOR}</td><td>紧急强切（confirm=true + 原因必填）</td></tr>
 * </table>
 *
 * <p><b>身份来自会话</b>：操作员取自 {@link Authentication}，请求体里的身份一律不信。
 * <p><b>默认关闭</b>：{@code gm.release.enabled=false} 时整个控制器不存在（404）。
 */
@RestController
@RequestMapping("/api/gm/release")
@ConditionalOnProperty(name = "gm.release.enabled", havingValue = "true")
public class ReleaseController {

    private final ReleaseService service;

    public ReleaseController(ReleaseService service) {
        this.service = service;
    }

    /** 全部发布记录。 */
    @GetMapping
    public List<ReleaseRecord> list() throws IOException {
        return service.list();
    }

    /** 发布详情：状态、档位、可执行动作与审计流水。 */
    @GetMapping("/{id}")
    public ReleaseService.ReleaseDetail detail(@PathVariable long id) throws IOException {
        return service.detail(id);
    }

    /** 创建发布（进入 PREPARE）。 */
    @PostMapping
    public ReleaseRecord create(@RequestBody(required = false) CreateRequest request,
                                Authentication authentication) throws IOException {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（releaseGroup 必填）");
        }
        return service.create(operator, new ReleaseService.CreateCommand(request.releaseGroup(),
                request.previousGroup(), request.build(), request.configVersion(), request.minClientAsset(),
                request.minClientVersion(), request.targetUnits(), request.targetShards(), request.reason()));
    }

    /** 登记目标单元/分片清单（仅 PREPARE）。 */
    @PostMapping("/{id}/targets")
    public ReleaseRecord registerTargets(@PathVariable long id,
                                         @RequestBody(required = false) TargetsRequest request,
                                         Authentication authentication) throws IOException {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（units 或 shards 必填）");
        }
        return service.registerTargets(operator, id,
                new ReleaseService.TargetsCommand(request.units(), request.shards(), request.reason()));
    }

    /** PREPARE → CANARY。 */
    @PostMapping("/{id}/canary")
    public ReleaseRecord startCanary(@PathVariable long id,
                                     @RequestBody(required = false) ActionRequest request,
                                     Authentication authentication) throws IOException {
        return service.startCanary(requireOperator(authentication), id, reasonOf(request));
    }

    /** 进入下一档扩量（5% → 25% → 50%）。 */
    @PostMapping("/{id}/step")
    public ReleaseRecord step(@PathVariable long id,
                              @RequestBody(required = false) ActionRequest request,
                              Authentication authentication) throws IOException {
        return service.step(requireOperator(authentication), id, reasonOf(request));
    }

    /** 全量切到新组（PROMOTE）。 */
    @PostMapping("/{id}/promote")
    public ReleaseRecord promote(@PathVariable long id,
                                 @RequestBody(required = false) ActionRequest request,
                                 Authentication authentication) throws IOException {
        return service.promote(requireOperator(authentication), id, reasonOf(request));
    }

    /** 观察窗结束，发布完成（DONE）。 */
    @PostMapping("/{id}/complete")
    public ReleaseRecord complete(@PathVariable long id,
                                  @RequestBody(required = false) ActionRequest request,
                                  Authentication authentication) throws IOException {
        return service.complete(requireOperator(authentication), id, reasonOf(request));
    }

    /** 停止扩量（ABORT，原因必填）。 */
    @PostMapping("/{id}/abort")
    public ReleaseRecord abort(@PathVariable long id,
                               @RequestBody(required = false) ActionRequest request,
                               Authentication authentication) throws IOException {
        return service.abort(requireOperator(authentication), id, reasonOf(request));
    }

    /** 回滚：按已切目标逆序指回旧组（原因必填）。 */
    @PostMapping("/{id}/rollback")
    public ReleaseRecord rollback(@PathVariable long id,
                                  @RequestBody(required = false) ActionRequest request,
                                  Authentication authentication) throws IOException {
        return service.rollback(requireOperator(authentication), id, reasonOf(request));
    }

    /** 紧急强切：二次确认 + 必填原因 + 操作者审计。 */
    @PostMapping("/{id}/force-handoff")
    public ReleaseRecord forceHandoff(@PathVariable long id,
                                      @RequestBody(required = false) ForceHandoffRequest request,
                                      Authentication authentication) throws IOException {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（unitId/shard、reason、confirm 必填）");
        }
        return service.forceHandoff(operator, id, request.unitId(), request.shard(), request.reason(),
                request.confirm());
    }

    private static String reasonOf(ActionRequest request) {
        return request == null ? null : request.reason();
    }

    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "必须由已认证的操作员发起");
        }
        return authentication.getName();
    }

    /** 状态/审计目录读写出错：是部署问题，不是请求问题。 */
    @ExceptionHandler(IOException.class)
    public ResponseStatusException onIoError(IOException e) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "发布状态目录不可读：" + e.getMessage());
    }

    /** 创建发布请求体。 */
    public record CreateRequest(String releaseGroup, String previousGroup, String build, String configVersion,
                                String minClientAsset, String minClientVersion, List<Integer> targetUnits,
                                List<String> targetShards, String reason) {
    }

    /** 登记目标清单请求体。 */
    public record TargetsRequest(List<Integer> units, List<String> shards, String reason) {
    }

    /** 普通动作请求体（reason 可选；ABORT/ROLLBACK 必填）。 */
    public record ActionRequest(String reason) {
    }

    /** 紧急强切请求体（confirm 必须显式 true + reason 必填）。 */
    public record ForceHandoffRequest(Integer unitId, String shard, String reason, boolean confirm) {
    }

    /** 装配：状态目录来自配置，开启后 root 必填。 */
    @Configuration
    @EnableConfigurationProperties(ReleaseProperties.class)
    @ConditionalOnProperty(name = "gm.release.enabled", havingValue = "true")
    public static class Config {

        @Bean
        public FileReleaseStore fileReleaseStore(ReleaseProperties properties) {
            if (properties.root().isBlank()) {
                throw new IllegalStateException("gm.release.root 必填（服务端发布状态与审计目录）");
            }
            return new FileReleaseStore(Path.of(properties.root()));
        }

        @Bean
        public ReleaseService releaseService(FileReleaseStore fileReleaseStore) {
            return new ReleaseService(fileReleaseStore, Clock.systemUTC());
        }
    }
}
