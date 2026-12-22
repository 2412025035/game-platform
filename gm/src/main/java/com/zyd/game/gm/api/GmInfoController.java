package com.zyd.game.gm.api;

import java.time.Instant;
import java.util.List;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.security.core.Authentication;
import org.springframework.core.SpringVersion;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 返回 GM 自身身份与运行环境。
 *
 * <p><b>这是 GM01 的唯一对外接口</b>：它证明「装配起来了、跑的是哪个构建」，
 * 不代表任何业务能力可用。业务可用性由后续的节点/RPC 探针回答，
 * 不能因为本接口 200 就认为游戏服可达。
 *
 * <p><b>并发</b>：字段在构造后只读，多个请求线程共享同一实例，无锁。
 *
 * <p><b>版本号来源</b>：{@code gm.version} 由 Maven 资源过滤注入（{@code @project.version@}）。
 * 写成配置而不是读 manifest，是因为从 IDE 或 {@code target/classes} 直接跑时没有 manifest，
 * 那时读到的是 null；而配置在两种运行方式下都存在，且与发布件一致。
 */
@RestController
@RequestMapping("/api/gm")
public class GmInfoController {

    private final String version;
    private final Instant startedAt;
    private final String slf4jVersion;

    public GmInfoController(@Value("${gm.version:dev}") String version,
                            ApplicationContext applicationContext) {
        this.version = version;
        // getStartupDate 是上下文首次刷新的时刻，比构造时刻更贴近「进程什么时候能服务」。
        this.startedAt = Instant.ofEpochMilli(applicationContext.getStartupDate());
        // SLF4J 的版本只能从包元数据读：它是运行期绑定，写进配置就和实际加载的 jar 脱钩了。
        this.slf4jVersion = LoggerFactory.class.getPackage().getImplementationVersion();
    }

    @GetMapping("/info")
    public GmInfo info(Authentication authentication) {
        List<String> roles = authentication == null ? List.of()
                : authentication.getAuthorities().stream()
                .map(org.springframework.security.core.GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .sorted()
                .toList();
        return new GmInfo(
                "gm",
                version,
                System.getProperty("java.version"),
                slf4jVersion,
                SpringVersion.getVersion(),
                startedAt,
                roles);
    }
}
