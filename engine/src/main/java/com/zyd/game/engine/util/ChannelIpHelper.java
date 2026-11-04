package com.zyd.game.engine.util;

import io.netty.channel.Channel;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * 网络辅助工具类。
 * <p>
 * 提供从 Netty Channel 中提取客户端IP地址的功能，
 * 并对IP字符串做安全截断（最长15字符）—— 截断的边界（IPv6 会被截短）见 {@link #checkIPString(String)}。
 * <p>
 * 2026-10-10 删掉了 {@code getSocketChannelIP(SocketChannel)}：全仓零调用点
 * （唯一在用的是 {@link #getNettyChannelIP(io.netty.channel.Channel)}，2 处）。
 * 本仓库对零引用代码的处置与此前删除 5 个零引用死文件一致。
 */
public class ChannelIpHelper {

    public static String getNettyChannelIP(Channel socketChannel){
        if (socketChannel == null) {
            return "null";
        }
        SocketAddress socketAddress = socketChannel.remoteAddress();
        if(socketAddress == null){
            return "null";
        }
        InetSocketAddress inetSocketAddress = (InetSocketAddress) socketAddress;
        InetAddress address = inetSocketAddress.getAddress();
        if (address == null) {
            return "null";
        }
        return checkIPString(address.getHostAddress());
    }

	public static String checkIPString(String str) {
		if (str == null) {
			return "null";
		} else if (str.length() > 15) {
			return str.substring(0, 15);
		} else {
			// 这里刻意不做正则校验（2026-10-10 把原来那句 "TODO 正则检测" 换成了这段说明）：
			// 1) 本方法的契约只是"给日志/会话标识用的规范化字符串"，调用方只有
			//    ChannelIpHelper.getRemoteIP → SessionImpl.getIP；2) 唯一需要校验 IP 合法性的消费方是
			//    AdminMessageHandler，它自己带着 accessiableIPRegex 做匹配 —— 在这里再校验一次，
			//    只会把"日志里看到一个奇怪 IP"变成"日志里看到 null"，反而丢线索。
			// 已知边界：长度 > 15 会被截断，而 IPv6 最长 45 字符（IPv4 最长 15），
			// 所以 IPv6 的日志会看到被截断的地址。这是既有行为，改它会改日志内容，需单独决策。
			return str;
		}
	}

}