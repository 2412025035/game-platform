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

    /** 方法名（绑定 codec 的键，必须与契约里的方法名一致）。 */
    public static final String METHOD_SNAPSHOT = "snapshot";

    private UserItemCalls() {
    }

    /**
     * 服务端绑定时用的编解码表。
     *
     * @return 方法名 → codec 的不可变映射
     */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_SNAPSHOT, new ItemSnapshotCodec());
    }
}
