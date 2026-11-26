package com.zyd.game.gm.user;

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
        Integer port = peer.port();
        if (port == null || port <= 0 || port > 65535) {
            throw new IllegalStateException("gm.item.peer.port 非法：" + port
                    + "（配了 host 就必须给出有效的互调端口；" + UserItemUnavailableException.REASON_NOT_CONFIGURED
                    + " 那条路径只用于「整条配置都没写」）");
        }
        long deadline = peer.deadlineMs() == null || peer.deadlineMs() <= 0
                ? GmItemProperties.DEFAULT_DEADLINE_MS
                : peer.deadlineMs();
        return new PeerUserItemClient(peer.host().trim(), port, deadline, peer.token());
    }
}
