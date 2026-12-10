package com.zyd.game.gm.configparam;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * 运营参数「一键发布」的接口（{@code /api/gm/config-params/publish}）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>POST</td><td>{@code /}</td><td>{@code GM_OPERATOR}</td>
 *     <td>读一份 {@code params.jsonl}（上传 或 GM 主机上的路径），写 base 并通知游戏服刷新</td></tr>
 * </table>
 *
 * <h2>两种来源，二选一</h2>
 * <ul>
 * <li>{@code file}（multipart）：从本机上传。日常发布走这条；</li>
 * <li>{@code path}：读 GM 主机上<b>已经存在</b>的文件（线上环境里放好的那份）。
 * 只允许 {@code gm.params.publish.allowed-roots} 里的目录 —— 「任意路径可读」
 * 等于把管理端变成一个文件读取器。</li>
 * </ul>
 * 两个都给、或都不给 → <b>400</b>：猜一个会让「我以为发的是 A」这种事发生。
 *
 * <h2>默认试运行</h2>
 * {@code dryRun} 默认 {@code true}：只算差量、不动库。确认后再发一次
 * {@code dryRun=false}。写 base 是永久改动（没有「回滚到上一份」的按钮），
 * 与内容表上传（写不可变快照、可切回旧行）不同，所以默认值反过来。
 *
 * <h2>失败映射</h2>
 * <ul>
 * <li>文件格式不合法 / 内容过大 / 路径不在白名单 / 两个来源都给 → <b>400</b>（一个字节都没写）；</li>
 * <li>逐台通知失败 → <b>不是错误</b>：应答里带 {@code peers} 结论，HTTP 200；</li>
 * <li>写库失败（事务回滚）→ <b>503</b> 并把原因带回（依赖不可用，不是请求错）。</li>
 * </ul>
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.params.publish.enabled} 与 {@code gm.params.enabled}
 * 必须同时为 {@code true}（见 {@link GmParamPublishRequirements}）。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/config-params/publish")
@ConditionalOnProperty(name = {"gm.params.publish.enabled", "gm.params.enabled"}, havingValue = "true")
public class GmParamPublishController {

    private final GmParamPublishService service;

    public GmParamPublishController(GmParamPublishService service) {
        this.service = service;
    }

    /**
     * 发布一份运营参数快照。
     *
     * @param file           上传的文件（与 {@code path} 二选一）
     * @param path           GM 主机上的文件路径（与 {@code file} 二选一）
     * @param reason         为什么发布（可选，进发布记录）
     * @param dryRun         默认 {@code true}：只算差量、不写库
     * @param notify         默认 {@code true}：写库成功后逐台通知游戏服刷新
     * @param force          默认 {@code false}；为 {@code true} 时「即使没有变化也通知」（补通知）
     * @param prune          默认 {@code true}：<b>整表替换</b> —— 文件里没有的键会从库里删掉；
     *                       只传单表（例如只改 activity）时传 {@code false}，否则会删掉其它表的键
     * @param authentication 当前认证（操作员由它产生）
     * @return 发布结果（含差量、被删的键、批次号、被覆盖遮蔽的键、逐台结论）
     * @throws IOException 读文件失败或格式不合法
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public GmParamPublishView publish(
            @RequestParam(name = "file", required = false) MultipartFile file,
            @RequestParam(name = "path", required = false) String path,
            @RequestParam(name = "reason", required = false) String reason,
            @RequestParam(name = "dryRun", defaultValue = "true") boolean dryRun,
            @RequestParam(name = "notify", defaultValue = "true") boolean notify,
            @RequestParam(name = "force", defaultValue = "false") boolean force,
            @RequestParam(name = "prune", defaultValue = "true") boolean prune,
            Authentication authentication) throws IOException {
        String operator = requireOperator(authentication);
        boolean hasFile = file != null && !file.isEmpty();
        boolean hasPath = path != null && !path.isBlank();
        if (hasFile && hasPath) {
            throw new IllegalArgumentException(
                    "file 与 path 只能给一个（同时给会让「我到底发了哪一份」说不清）");
        }
        if (!hasFile && !hasPath) {
            throw new IllegalArgumentException(
                    "要给一个 file（上传）或 path（读 GM 主机上已有的文件）");
        }
        if (hasFile) {
            return service.publish(operator, file.getOriginalFilename(), file.getBytes(),
                    reason, dryRun, notify, force, prune);
        }
        return service.publishFile(operator, Path.of(path.trim()), reason, dryRun, notify, force, prune);
    }

    /** 参数非法 / 文件不合法 → 400（此时一个字节都没写）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("reason", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    /** 读文件失败或内容格式不合法 → 400（同样是「什么都没写」）。 */
    @ExceptionHandler(IOException.class)
    public ResponseEntity<Map<String, String>> badFile(IOException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("reason", "BAD_SNAPSHOT", "message", String.valueOf(e.getMessage())));
    }

    /** 写库失败（事务已回滚）→ 503：依赖不可用，不是请求写错了。 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> unavailable(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("reason", "PUBLISH_FAILED", "message", String.valueOf(e.getMessage())));
    }

    /**
     * 操作员必须来自认证会话。
     *
     * <p>匿名认证的 {@code isAuthenticated()} 也是 true，所以要单独判 —— 否则匿名访问会被记成
     * 「一个叫 anonymousUser 的操作员」，而发布记录里那一列正是事后追责的依据。
     */
    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "发布参数必须由已认证的操作员发起（操作员进发布记录，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
