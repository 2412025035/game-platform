package com.zyd.game.gm.asset;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 客户端资源发布页的接口。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /api/gm/asset-release/matrix}</td><td>{@code GM_VIEWER}</td><td>app × group 当前版本矩阵</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/asset-release/promote}</td><td>{@code GM_OPERATOR}</td><td>把源组提升到目标组（放量 / 回滚）</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/asset-release/journal}</td><td>{@code GM_VIEWER}</td><td>最近发布流水</td></tr>
 * </table>
 *
 * <p><b>身份来自会话</b>：操作员取自 {@link Authentication}，请求体里的身份一律不信。
 *
 * <p><b>默认关闭</b>：{@code gm.asset-release.enabled=false} 时整个控制器不存在（404）。
 */
@RestController
@RequestMapping("/api/gm/asset-release")
@ConditionalOnProperty(name = "gm.asset-release.enabled", havingValue = "true")
public class AssetReleaseController {

    private final AssetReleaseStore store;

    public AssetReleaseController(AssetReleaseStore store) {
        this.store = store;
    }

    /** 当前矩阵：每个 app 每个组指向的 buildId。 */
    @GetMapping("/matrix")
    public MatrixView matrix() throws IOException {
        Map<String, Map<String, AssetReleaseStore.GroupEntry>> apps = store.matrix();
        return new MatrixView(store.defaultGroup(), store.shell(), apps);
    }

    /** 最近发布流水。 */
    @GetMapping("/journal")
    public List<AssetReleaseStore.JournalEntry> journal(@RequestParam(name = "limit", defaultValue = "50") int limit)
            throws IOException {
        return store.recentJournal(limit);
    }

    /**
     * 提升：把 {@code fromGroup} 的清单复制到 {@code toGroup}。
     *
     * <p>放量就是「canary-a → default」或「default → canary-b」；回滚就是把旧组指回去。
     * 目标组已有不同内容时默认拒绝，需显式 {@code force}。
     */
    @PostMapping("/promote")
    public AssetReleaseStore.ReleaseResult promote(@RequestBody(required = false) PromoteRequest request,
                                                   Authentication authentication) throws IOException {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（appId / fromGroup / toGroup 必填）");
        }
        return store.promote(operator, request.appId(), request.fromGroup(), request.toGroup(),
                request.force(), request.reason());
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

    /** 目录/文件读写出错：是部署问题，不是请求问题。 */
    @ExceptionHandler(IOException.class)
    public ResponseStatusException onIoError(IOException e) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "发布目录不可读：" + e.getMessage());
    }

    /**
     * 提升的请求体。
     *
     * @param appId     应用 id（{@code shell} 表示外壳）
     * @param fromGroup 源组
     * @param toGroup   目标组
     * @param force     目标组已有不同版本时是否覆盖
     * @param reason    操作原因（进流水）
     */
    public record PromoteRequest(String appId, String fromGroup, String toGroup, boolean force, String reason) {
    }

    /**
     * 矩阵视图。
     *
     * @param defaultGroup 默认组名
     * @param shell        外壳摘要（可能为 null）
     * @param apps         appId → (group → 摘要)
     */
    public record MatrixView(String defaultGroup, AssetReleaseStore.GroupEntry shell,
                             Map<String, Map<String, AssetReleaseStore.GroupEntry>> apps) {
    }

    /** 装配：发布目录来自配置，时钟可注入（流水时间）。 */
    @Configuration
    @EnableConfigurationProperties(AssetReleaseProperties.class)
    @ConditionalOnProperty(name = "gm.asset-release.enabled", havingValue = "true")
    public static class Config {

        @Bean
        public AssetReleaseStore assetReleaseStore(AssetReleaseProperties properties) {
            if (properties.root() == null || properties.root().isBlank()) {
                throw new IllegalStateException("gm.asset-release.root 必填（客户端发布目录）");
            }
            return new AssetReleaseStore(Path.of(properties.root()), properties.defaultGroup(), Clock.systemUTC());
        }
    }
}
