package com.zyd.game.rpc.account;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 账号 / 用户解析的操作名与编解码表（两侧共用同一份）。
 *
 * <p>操作名由框架推导，不手写字符串：拼错仍然编译通过，对端却回 {@code UNSUPPORTED}，
 * 看起来像「对方没部署这条操作」。
 */
public final class AccountCalls {

    /** 操作名：{@code account.resolveOrCreate}。 */
    public static final String OPERATION_ACCOUNT =
            PeerContracts.operationOf(AccountContract.class, "resolveOrCreate");

    /** 操作名：{@code user.resolveOrCreate}。 */
    public static final String OPERATION_USER =
            PeerContracts.operationOf(UserResolveContract.class, "resolveOrCreate");

    /** 操作名：{@code user.listRoles}。 */
    public static final String OPERATION_USER_ROLES =
            PeerContracts.operationOf(UserRolesContract.class, "listRoles");

    /** 角色查询方法名（绑定 codec 的键）。 */
    public static final String USER_ROLES_METHOD = "listRoles";

    /** 操作名：{@code account.authIdCard}。 */
    public static final String OPERATION_AUTH_ID_CARD =
            PeerContracts.operationOf(AuthIdCardContract.class, "authIdCard");

    /** 方法名（绑定 codec 的键）。 */
    public static final String METHOD = "resolveOrCreate";

    /** 实名的方法名（绑定 codec 的键）。 */
    public static final String AUTH_ID_CARD_METHOD = "authIdCard";

    private AccountCalls() {
    }

    /** {@link AccountContract} 绑定时用的编解码表。 */
    public static Map<String, PeerMethodCodec> accountCodecs() {
        return Map.of(METHOD, new AccountResolveCodec());
    }

    /** {@link UserResolveContract} 绑定时用的编解码表。 */
    public static Map<String, PeerMethodCodec> userCodecs() {
        return Map.of(METHOD, new UserResolveCodec());
    }

    /** {@link UserRolesContract} 绑定时用的编解码表。 */
    public static Map<String, PeerMethodCodec> userRolesCodecs() {
        return Map.of(USER_ROLES_METHOD, new UserRolesCodec());
    }

    /** {@link AuthIdCardContract} 绑定时用的编解码表。 */
    public static Map<String, PeerMethodCodec> authIdCardCodecs() {
        return Map.of(AUTH_ID_CARD_METHOD, new AuthIdCardCodec());
    }
}
