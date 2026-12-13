package com.zyd.game.rpc.useritem;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 这个契约的操作名与编解码表（两侧共用同一份，避免各写一半）。
 *
 * <p><b>{@link #OPERATION} 由框架推导而不是手写</b>：{@code @PeerContract("user.item")}
 * + 方法名 {@code snapshot}。手写字符串的风险是拼错了仍然编译通过，而对端回
 * {@code UNSUPPORTED} —— 那看起来像「对方没部署这条操作」，会把人引向发布状态排查。
 * 这里用 {@link PeerContracts#operationOf(Class, String)} 直接算，改前缀或方法名时
 * 两侧一起变。
 */
public final class UserItemCalls {

    /** 操作名：{@code user.item.snapshot}。 */
    public static final String OPERATION = PeerContracts.operationOf(UserItemContract.class, "snapshot");

    /** 操作名：{@code user.item.grant}（ITEM04 的写入口）。 */
    public static final String OPERATION_GRANT =
            PeerContracts.operationOf(UserItemGrantContract.class, "grant");

    /** 操作名：{@code user.item.exchange}（同用户兑换）。 */
    public static final String OPERATION_EXCHANGE =
            PeerContracts.operationOf(UserItemExchangeContract.class, "exchange");

    /** 操作名：{@code user.item.preview}（发放前只读演算）。 */
    public static final String OPERATION_PREVIEW =
            PeerContracts.operationOf(UserItemPreviewContract.class, "preview");

    /** 方法名（绑定 codec 的键，必须与契约里的方法名一致）。 */
    public static final String METHOD_SNAPSHOT = "snapshot";

    /** 方法名：发放。 */
    public static final String METHOD_GRANT = "grant";

    /** 方法名：兑换。 */
    public static final String METHOD_EXCHANGE = "exchange";

    /** 方法名：预览。 */
    public static final String METHOD_PREVIEW = "preview";

    private UserItemCalls() {
    }

    /**
     * 快照操作绑定时用的编解码表。
     *
     * <p>与 {@link #grantCodecs()} 分开：{@code PeerBindings.bind} 要求 codec 表与契约方法
     * <b>完全一致</b>，多一条会抛（「codec 对应的契约方法不存在」）。
     *
     * @return 方法名 → codec 的不可变映射
     */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_SNAPSHOT, new ItemSnapshotCodec());
    }

    /**
     * 发放操作绑定时用的编解码表（理由见 {@link #codecs()}）。
     *
     * @return 方法名 → codec 的不可变映射
     */
    public static Map<String, PeerMethodCodec> grantCodecs() {
        return Map.of(METHOD_GRANT, new ItemGrantCodec());
    }

    /** 兑换操作绑定时用的编解码表（必须与 {@link UserItemExchangeContract} 的唯一方法一致）。 */
    public static Map<String, PeerMethodCodec> exchangeCodecs() {
        return Map.of(METHOD_EXCHANGE, new ItemExchangeCodec());
    }

    /** 预览操作编解码表。 */
    public static Map<String, PeerMethodCodec> previewCodecs() {
        return Map.of(METHOD_PREVIEW, new ItemPreviewCodec());
    }
}
