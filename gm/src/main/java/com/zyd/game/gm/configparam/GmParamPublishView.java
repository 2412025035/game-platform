package com.zyd.game.gm.configparam;

import java.util.List;

import com.zyd.game.gm.peer.GmPeerCalls;

/**
 * <b>运营参数一键发布的结果</b>。
 *
 * <p>把「试运行（dryRun）」与「真的写了」放在同一个形状里，靠 {@link #applied} 区分：
 * 操作员先看一眼 diff，再加 {@code dryRun=false} 重发同一份文件 —— 两次应答能直接对照，
 * 不需要记住上一次的数字。
 *
 * <p><b>{@code batchVersion} 为 {@code null} 的三种情况</b>都要能读出来：
 * 试运行（没写）、没有变化（没写行、也没写记录）、以及解析后一行都没有的空文件。
 * 把它当成「失败」是错的 —— 详见 {@link GmParamPublishService} 的失败语义。
 * 其中「没有变化 + {@code force=true}」时 {@code batchVersion} 仍为 {@code null}，
 * 但 {@link #peers()} 非空：那是一次<b>补通知</b>（不写库、只让对端重读一次参数）。
 *
 * @param applied      是否真的写库（{@code false} = 试运行）
 * @param env          环境名（{@code config_param.Env}）
 * @param source       来源：上传的文件名，或 GM 主机上的绝对路径
 * @param digest       内容的 sha256（64 位十六进制）；同一份文件重复发布会得到同一个值
 * @param parsed       解析出的行数（判重之后）
 * @param inserted     新增行数（库里原本没有这个键）
 * @param updated      修改行数（值变了）
 * @param unchanged    未变化行数（不写，也不刷新 {@code UpdatedAtMs}）
 * @param batchVersion 本次批次号；没写库时为 {@code null}
 * @param masked       本次要写、但当前被 GM 覆盖遮蔽的键（写了也不会立刻生效）
 * @param peers        逐台通知的结论；没有配对端或没有变化时为空列表
 */
public record GmParamPublishView(
        boolean applied,
        String env,
        String source,
        String digest,
        int parsed,
        int inserted,
        int updated,
        int unchanged,
        Long batchVersion,
        List<String> masked,
        List<GmPeerCalls.PeerOutcome> peers) {

    public GmParamPublishView {
        masked = masked == null ? List.of() : List.copyOf(masked);
        peers = peers == null ? List.of() : List.copyOf(peers);
    }

    /** 通知成功台数。 */
    public int okCount() {
        int ok = 0;
        for (GmPeerCalls.PeerOutcome outcome : peers) {
            if (outcome.ok()) {
                ok++;
            }
        }
        return ok;
    }

    /** 通知失败台数。 */
    public int failedCount() {
        return peers.size() - okCount();
    }
}
