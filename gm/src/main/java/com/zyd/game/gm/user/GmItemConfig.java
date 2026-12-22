package com.zyd.game.gm.user;

import java.util.List;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 物品查询的装配。
 *
 * <p><b>未配置时不抛、也不返回空</b>：这里仍然给出一个 {@link UserItemClient}，
 * 但它的实现只做一件事 —— 抛 {@link UserItemUnavailableException}（原因
 * {@code ITEM_PEER_NOT_CONFIGURED}）。理由：GM 能起来（其它功能照常可用），
 * 而查询接口明确说「这个部署没连游戏服」，页面不会把它显示成空背包。
 *
 * <p><b>为什么这里不 fail-closed</b>：与审计相反。审计缺配置等于「以为在记、其实没记」，
 * 必须拒绝启动；而物品查询缺对端只是「这个部署不提供这项查询」，
 * 让整个管理端起不来是过度反应 —— 踢人、看操作记录都不需要它。
 */
@Configuration
@EnableConfigurationProperties(GmItemProperties.class)
public class GmItemConfig {

    @Bean
    public UserItemClient userItemClient(GmItemProperties properties) {
        GmItemProperties.Peer peer = properties == null ? null : properties.peer();
        if (peer == null || peer.host() == null || peer.host().isBlank()) {
            return userId -> {
                throw new UserItemUnavailableException(UserItemUnavailableException.REASON_NOT_CONFIGURED,
                        "本进程未配置游戏服地址（gm.item.peer.host），无法查询用户物品", null);
            };
        }
        return new PeerUserItemClient(peer.host().trim(), requirePort(peer), deadlineOf(peer), peer.token());
    }

    /**
     * 发放出口。
     *
     * <p>与查询分开装配（两个接口），未配置时给出「明确报未配置」的占位实现：
     * 受理意图会先落库（{@code ACCEPTED}），派发时才回 503 并把命令记成
     * {@code REJECTED}（确定没执行）—— 运维配好地址后可以用<b>新的</b>命令重发，
     * 因为旧的这条确实一个字节都没发出去。
     */
    @Bean
    public UserItemGrantClient userItemGrantClient(GmItemProperties properties) {
        GmItemProperties.Peer peer = properties == null ? null : properties.peer();
        if (peer == null || peer.host() == null || peer.host().isBlank()) {
            return new UserItemGrantClient() {
                @Override
                public GmItemGrantView grant(String commandId, long userId, String reason,
                                             String operator, List<GmItemCommand.Row> items) {
                    throw notConfigured();
                }

                @Override
                public GmItemGrantView grant(String commandId, long userId, String reason,
                                             String operator, List<GmItemCommand.Row> items,
                                             com.zyd.game.rpc.useritem.ItemGrantConfirmation confirmation) {
                    throw notConfigured();
                }

                private UserItemUnavailableException notConfigured() {
                    return new UserItemUnavailableException(
                            UserItemUnavailableException.REASON_NOT_CONFIGURED,
                            "本进程未配置游戏服地址（gm.item.peer.host），无法发放物品", null);
                }
            };
        }
        return new PeerUserItemClient(peer.host().trim(), requirePort(peer), deadlineOf(peer), peer.token());
    }

    /**
     * 预览出口（只读演算）。
     *
     * <p>没配游戏服地址时给 {@code null}：审批仍可用，只是审批行不冻结定义版本
     * （与 C4 之前的行为一致）。这与查询/发放的「占位实现」不同 —— 占位实现会抛，
     * 而预览缺失在审批流程里应当是「退化为不含定义版本」，不是让整个审批不可用。
     */
    @Bean
    @org.springframework.context.annotation.Primary
    public UserItemPreviewClient userItemPreviewClient(GmItemProperties properties) {
        GmItemProperties.Peer peer = properties == null ? null : properties.peer();
        if (peer == null || peer.host() == null || peer.host().isBlank()) {
            return null;
        }
        return new PeerUserItemClient(peer.host().trim(), requirePort(peer), deadlineOf(peer), peer.token());
    }

    private static int requirePort(GmItemProperties.Peer peer) {
        Integer port = peer.port();
        if (port == null || port <= 0 || port > 65535) {
            throw new IllegalStateException("gm.item.peer.port 非法：" + port
                    + "（配了 host 就必须给出有效的互调端口；" + UserItemUnavailableException.REASON_NOT_CONFIGURED
                    + " 那条路径只用于「整条配置都没写」）");
        }
        return port;
    }

    private static long deadlineOf(GmItemProperties.Peer peer) {
        return peer.deadlineMs() == null || peer.deadlineMs() <= 0
                ? GmItemProperties.DEFAULT_DEADLINE_MS
                : peer.deadlineMs();
    }
}
