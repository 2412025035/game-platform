package com.zyd.game.gm.configparam;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 运营参数「一键发布」的配置（{@code gm.params.publish.*}）。
 *
 * <h2>为什么单独一组键，不并进 {@code gm.params}</h2>
 * {@code gm.params} 管的是「看参数 + 改单条覆盖」，写的是 {@code config_override}；
 * 发布写的是 base（{@code config_param}）与发布记录（{@code config_param_publish}），
 * 它需要另一组依赖（对端列表、可读目录、上传上限）。混成一组会让「只想给运营看页面」
 * 的部署被迫填对端地址。
 *
 * <h2>三道闸门都不是可选项</h2>
 * <ul>
 * <li>{@link #enabled} 默认 {@code false}：写 base 是永久改动，默认关着；</li>
 * <li>{@link #allowedRoots} 为空 = <b>不允许按路径读</b>，只能上传；
 * 因为「读 GM 主机上的任意文件」等于把管理端变成一个文件读取器；</li>
 * <li>{@link #maxBytes} 挡住「把几百兆的日志当参数文件传上来」，那时解析会在内存里炸掉。</li>
 * </ul>
 *
 * <p><b>与 {@code gm.params.enabled} 的关系</b>：发布要读写同一批表，所以两个开关必须同时为
 * {@code true}。只开发布不开参数会在启动期失败并指名缺哪个键（见
 * {@code GmParamPublishRequirements}）：静默 404 会让人以为是路径写错。
 *
 * @param enabled      是否启用一键发布；默认 {@code false}
 * @param allowedRoots 允许按 {@code path} 读取的根目录（多个用逗号分隔）；空 = 只允许上传
 * @param maxBytes     单次上传/读取的内容上限（字节）；默认 {@value #DEFAULT_MAX_BYTES}
 * @param peers        要被通知的游戏服（{@code host:port}，逗号分隔）；空 = 写库但不通知
 * @param token        与对端共用的口令；空 = 不带口令（对端没开校验时可用）
 * @param deadlineMs   单台通知超时（毫秒）；默认 {@value #DEFAULT_DEADLINE_MS}
 */
@ConfigurationProperties("gm.params.publish")
public record GmParamPublishProperties(
        boolean enabled,
        List<String> allowedRoots,
        Long maxBytes,
        List<String> peers,
        String token,
        Long deadlineMs) {

    /** 默认上限 10 MB：运营参数是几十到几百行，超过这个量的东西不是参数文件。 */
    public static final long DEFAULT_MAX_BYTES = 10L * 1024 * 1024;

    /** 默认单台超时 2 秒（与内容表切换一致）。 */
    public static final long DEFAULT_DEADLINE_MS = 2000L;

    public GmParamPublishProperties {
        // 环境变量写成 GM_PARAMS_PUBLISH_ALLOWED_ROOTS 时，空值会被绑定成 [""]（一个空串元素），
        // 不过滤的话「一个空根」会进白名单，看起来像配了、其实什么都没配。
        List<String> roots = new ArrayList<String>();
        if (allowedRoots != null) {
            for (String root : allowedRoots) {
                if (root != null && !root.isBlank()) {
                    roots.add(root.trim());
                }
            }
        }
        allowedRoots = List.copyOf(roots);
        List<String> peerList = new ArrayList<String>();
        if (peers != null) {
            for (String peer : peers) {
                if (peer != null && !peer.isBlank()) {
                    peerList.add(peer.trim());
                }
            }
        }
        peers = List.copyOf(peerList);
        maxBytes = (maxBytes == null || maxBytes <= 0) ? DEFAULT_MAX_BYTES : maxBytes;
        deadlineMs = (deadlineMs == null || deadlineMs <= 0) ? DEFAULT_DEADLINE_MS : deadlineMs;
        token = token == null ? "" : token.trim();
    }
}
