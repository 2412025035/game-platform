package com.zyd.game.gm.configtable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.zyd.game.config.runtime.ConfigTableException;

/**
 * 内容表快照的上传与查看（{@code /api/gm/config-tables}）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>POST</td><td>{@code /}</td><td>{@code GM_OPERATOR}</td>
 *     <td>上传一份快照（一个 zip，或一组含 {@code manifest.jsonl} 的文件）</td></tr>
 * <tr><td>GET</td><td>{@code /}</td><td>{@code GM_VIEWER}</td><td>列出已入库的快照</td></tr>
 * </table>
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.config-tables.enabled=false}（默认）时本类不注册，
 * 访问得到 404 —— 那表示「这个部署没开内容表上传」，不是路径写错。
 *
 * <p><b>失败映射</b>：不是完整快照（缺清单 / 哈希不符 / zip 越界）→ <b>400</b> 并把原因带回；
 * 上传过大 / 文件名越界 → <b>400</b>；读写出错 → <b>500</b>。
 *
 * <p><b>为什么应答里带 {@code applyCommand}</b>：GM 没有推送到游戏服的管理通道，
 * 「让线上生效」由操作员在目标服执行；见 {@link GmConfigTableView}。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/config-tables")
@ConditionalOnProperty(name = "gm.config-tables.enabled", havingValue = "true")
public class GmConfigTableController {

    private final GmConfigTableService service;

    private final GmConfigTableApplyService applyService;

    public GmConfigTableController(GmConfigTableService service,
                                   GmConfigTableApplyService applyService) {
        this.service = service;
        this.applyService = applyService;
    }

    /**
     * 上传一份快照。
     *
     * @param label 可选名字（进目录名，便于人认）
     * @param files 一个 zip，或一组配置文件（必须含 {@code manifest.jsonl}）
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<GmConfigTableView> upload(
            @RequestParam(name = "label", required = false) String label,
            @RequestParam(name = "file") MultipartFile[] files,
            org.springframework.security.core.Authentication authentication) throws IOException {
        String operator = authentication == null ? "unknown" : authentication.getName();
        List<GmConfigTableService.UploadedFile> uploaded = new ArrayList<>(files.length);
        for (MultipartFile file : files) {
            uploaded.add(new GmConfigTableService.UploadedFile(
                    file.getOriginalFilename(), file.getBytes()));
        }
        GmConfigTableView view = service.store(label, operator, uploaded);
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    /**
     * 只切换生效指针（不通知游戏服）。
     *
     * <p>与 {@link #apply(String)} 分开：让运维能「先切好、确认库里的指针对了，再通知」。
     */
    @org.springframework.web.bind.annotation.PostMapping("/{snapshotId}/activate")
    public ResponseEntity<Map<String, Object>> activate(
            @org.springframework.web.bind.annotation.PathVariable String snapshotId) {
        boolean ok = service.activate(snapshotId);
        if (!ok) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "SNAPSHOT_NOT_FOUND",
                    "message", "环境「" + service.env() + "」里没有快照 " + snapshotId));
        }
        return ResponseEntity.ok(Map.of(
                "ok", true,
                "env", service.env(),
                "snapshotId", snapshotId));
    }

    /**
     * 切换生效并通知全部对端（一步完成线上替换）。
     *
     * @param snapshotId 清单哈希
     */
    @org.springframework.web.bind.annotation.PostMapping("/{snapshotId}/apply")
    public GmConfigTableApplyService.ApplyResult apply(
            @org.springframework.web.bind.annotation.PathVariable String snapshotId) {
        return applyService.apply(snapshotId);
    }

    /** 列出已入库的快照（新的在前）。 */
    @GetMapping
    public List<GmConfigTableView> list() throws IOException {
        return service.list();
    }

    /** 不是一份完整快照 —— 这是请求内容的问题，回 400。 */
    @ExceptionHandler(ConfigTableException.class)
    public ResponseEntity<Map<String, String>> onNotASnapshot(ConfigTableException e) {
        return ResponseEntity.badRequest().body(Map.of(
                "error", "NOT_A_SNAPSHOT",
                "message", String.valueOf(e.getMessage())));
    }

    /** 参数问题（太大 / 文件名越界 / 没文件）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> onBadRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of(
                "error", "BAD_REQUEST",
                "message", String.valueOf(e.getMessage())));
    }
}
