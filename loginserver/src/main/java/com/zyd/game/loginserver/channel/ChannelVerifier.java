package com.zyd.game.loginserver.channel;

import java.util.Optional;

/**
 * 渠道鉴权的<b>端口</b>：把「渠道 token」换成「第三方账号」，或者拒绝。
 *
 * <p><b>为什么是端口而不是直接调某个 SDK</b>：渠道校验是外部依赖（HTTP + 各家签名算法），
 * 而登录链路的其余部分（会话签发、位置写入）不该被它拖住。端口让：
 * ① 生产用真实校验器；② 测试用桩；③ <b>没有配置校验器时拒绝启动</b>，而不是放行。
 *
 * <p><b>fail-closed 是硬要求</b>：返回空表示「校验失败」，调用方必须拒绝登录。
 * 实现<b>不得</b>在「渠道服务不可达」时返回一个猜测的账号。
 */
public interface ChannelVerifier {

    /**
     * 校验渠道 token。
     *
     * @param platform 平台标识
     * @param token    渠道下发的 token / 验证票据
     * @return 校验通过时为身份；token 无效、过期或渠道不可达时为空
     */
    Optional<ChannelIdentity> verify(String platform, String token);
}
