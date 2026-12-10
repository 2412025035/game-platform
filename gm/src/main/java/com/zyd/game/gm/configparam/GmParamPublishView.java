package com.zyd.game.gm.configparam;

import java.util.ArrayList;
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
 * @param deleted      整表替换时删掉的行数（文件里没有、库里却有的键）；试运行时是「将要删除」
 * @param batchVersion 本次批次号；没写库时为 {@code null}
 * @param masked       本次要写、但当前被 GM 覆盖遮蔽的键（写了也不会立刻生效）
 * @param peers        逐台通知的结论；没有配对端或没有变化时为空列表
 * @param deletedKeys  被删掉的键（{@code 表.键}），最多列 {@value #MAX_LISTED_KEYS} 条供核对
 * @param prune        这次是否做了整表替换（{@code false} = 只 upsert，不动多余键）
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
        int deleted,
        Long batchVersion,
        List<String> masked,
        List<GmPeerCalls.PeerOutcome> peers,
        List<String> deletedKeys,
        boolean prune) {

    /** 应答里最多列出多少条被删的键（再多就只给计数，避免应答变成一篇清单）。 */
    public static final int MAX_LISTED_KEYS = 50;

    public GmParamPublishView {
        masked = masked == null ? List.of() : List.copyOf(masked);
        peers = peers == null ? List.of() : List.copyOf(peers);
        List<String> listed = new ArrayList<String>();
        if (deletedKeys != null) {
            for (String key : deletedKeys) {
                if (key != null && listed.size() < MAX_LISTED_KEYS) {
                    listed.add(key);
                }
            }
        }
        deletedKeys = List.copyOf(listed);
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
