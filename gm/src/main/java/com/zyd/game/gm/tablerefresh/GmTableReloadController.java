package com.zyd.game.gm.tablerefresh;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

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
 * <b>读表刷库</b>（{@code /api/gm/table-reload}）：上传「导出后的表」，整表替换进目标库。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>POST</td><td>{@code /}</td><td>{@code GM_OPERATOR}</td>
 *     <td>上传一个或多个 {@code <表名>.json}（导出产物），逐表整表替换</td></tr>
 * </table>
 *
 * <h2>文件名就是表名</h2>
 * 2026-12-10 用户定：「导出时导出成英文文件，英文和数据库表名对应」，
 * 所以 {@code activity_a_param.json} 刷的就是表 {@code activity_a_param}。
 * 表名必须出现在 {@code gm.table-reload.tables} 白名单里（空 = 一个都不许刷）。
 *
 * <h2>默认试运行</h2>
 * {@code dryRun} 默认 {@code true}：只校验（列是否都存在、必填列是否齐）并给出
 * 「每张表将写入几行、将删除几行」。确认后再发一次 {@code dryRun=false}。
 * 整表替换是<b>不可逆</b>的（没有「回滚到上一份」的按钮），所以默认值反过来。
 *
 * <h2>失败映射</h2>
 * <ul>
 * <li>文件格式/列不匹配/表不在白名单 → <b>400</b>（此时一个字节都没写）；</li>
 * <li>逐表执行失败 → <b>200</b>，结论里逐表给 {@code ok/failed}（已提交的表不回滚）；</li>
 * <li>整批执行异常 → <b>503</b>。</li>
 * </ul>
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.table-reload.enabled} 与 {@code gm.params.enabled}
 * 必须同时为 {@code true}（见 {@link GmTableReloadRequirements}）。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/table-reload")
@ConditionalOnProperty(name = {"gm.table-reload.enabled", "gm.params.enabled"}, havingValue = "true")
public class GmTableReloadController {

    private final TableReloadService service;

    public GmTableReloadController(TableReloadService service) {
        this.service = service;
    }

    /**
     * 刷库。
     *
     * @param files          上传的文件（每个文件一张表，文件名 = 表名）
     * @param reason         为什么刷（可选，进记录）
     * @param dryRun         默认 {@code true}：只校验与算计划，不写库
     * @param authentication 当前认证（操作员由它产生）
     * @return 逐表计划与结论
     * @throws IOException 读上传内容失败
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TableReloadService.ReloadResult reload(
            @RequestParam(name = "file") MultipartFile[] files,
            @RequestParam(name = "reason", required = false) String reason,
            @RequestParam(name = "dryRun", defaultValue = "true") boolean dryRun,
            Authentication authentication) throws IOException {
        String operator = requireOperator(authentication);
        if (files == null || files.length == 0) {
            throw new IllegalArgumentException(
                    "没有上传任何文件（一个文件对应一张表，文件名即表名，例如 activity_a_param.json）");
        }
        List<TableReloadService.UploadedFile> uploaded = new ArrayList<TableReloadService.UploadedFile>(
                files.length);
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                continue;
            }
            uploaded.add(new TableReloadService.UploadedFile(file.getOriginalFilename(), file.getBytes()));
        }
        return service.reload(operator, uploaded, reason, dryRun);
    }

    /** 文件/列/白名单问题 → 400（此时一个字节都没写）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<java.util.Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(java.util.Map.of("reason", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    /** 目标库结构问题（表不存在 / 连不上）→ 503：依赖不可用，不是请求写错。 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<java.util.Map<String, String>> unavailable(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(java.util.Map.of("reason", "TABLE_RELOAD_FAILED", "message",
                        String.valueOf(e.getMessage())));
    }

    /**
     * 操作员必须来自认证会话。
     *
     * <p>匿名认证的 {@code isAuthenticated()} 也是 true，所以要单独判 ——
     * 否则匿名访问会被记成「一个叫 anonymousUser 的操作员」，
     * 而刷库记录里那一列正是事后追责的依据。
     */
    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "刷库必须由已认证的操作员发起（操作员进刷库记录，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
