package com.zyd.game.engine.transport.tls;

import java.io.File;

import javax.net.ssl.SSLException;

import com.zyd.game.engine.api.log.EngineLogger;

import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

import java.util.Collections;
import java.util.List;

/**
 * 把 {@link TlsConfig} 变成 Netty 的 {@code SslContext}，并把<b>所有配置错误变成启动期可见的失败</b>。
 *
 * <h2>为什么全部在启动期失败（而不是打 WARN 后继续）</h2>
 * 这条是 TLS 的<b>红线</b>：{@code tls} 块写错了却继续跑，结果就是"以为加密了、其实在明文传输凭据" ——
 * 那比"起不来"危险得多，而且从外部完全看不出来（端口开着、请求也能回）。
 * 所以这里的每一条错误都抛 {@link IllegalStateException}，消息里带上
 * <b>是哪个端点</b>（{@code label}，例如 {@code transportEngines[0]}）、<b>哪个键</b>、
 * <b>期望什么</b>与<b>实际拿到了什么</b>。
 *
 * <h2>唯一入口：{@link #createIfEnabled}</h2>
 * {@code null} 配置 → {@code null} 上下文 = 明文。这是"加密默认关闭"的落地点：
 * 调用方（{@code AbstractTransportEngine}）拿到 {@code null} 就不往管线里插 {@code SslHandler}。
 *
 * <h2>ALPN</h2>
 * 由调用方按协议给：裸 TCP 不需要 ALPN（{@link #NO_ALPN}），
 * WebSocket 走 {@link #ALPN_HTTP_1_1}。放在这里而不是配置里，是因为它属于<b>协议</b>知识，
 * 不是部署选项 —— 让运维去配 ALPN 只会多一个配错的机会。
 *
 * <h2>并发约定</h2>
 * 无状态工具类。{@code SslContext} 由调用方在<b>引擎构造期单线程</b>建一次并长期持有；
 * Netty 的 {@code SslContext} 建好之后是线程安全的、可被多连接共享。
 */
public final class TlsContextFactory {

    /** 不协商 ALPN（裸 TCP 用）。 */
    public static final List<String> NO_ALPN = Collections.emptyList();

    /**
     * 声明只支持 {@code http/1.1}（{@code wss} 用）。
     * <p>
     * 浏览器打开 {@code wss://} 时在 ALPN 里只提供 {@code http/1.1}（WebSocket 没有 h2 版本），
     * 所以这里声明它就够了。选 {@code ACCEPT} 作为"没匹配上"的行为：
     * 与其让一个不声明 ALPN 的客户端（例如 JDK 的 {@code SSLSocket} 默认不发 ALPN）
     * 直接握手失败，不如退回 HTTP/1.1 —— 那本来就是唯一可能的结果。
     */
    public static final List<String> ALPN_HTTP_1_1 =
            Collections.singletonList(ApplicationProtocolNames.HTTP_1_1);

    private TlsContextFactory() {
    }

    /**
     * 按配置构造服务端 {@code SslContext}。
     *
     * @param config        端点的 TLS 配置；{@code null} = 没配 = 明文（返回 {@code null}）
     * @param label         诊断用的端点标识（例如 {@code transportEngines[0]}），只用于错误消息
     * @param alpnProtocols 该协议要声明的 ALPN 协议（{@link #NO_ALPN} = 不声明）
     * @return 服务端上下文；{@code config == null} 时返回 {@code null}
     * @throws IllegalStateException 证书 / 私钥 / 信任根缺失或不可读，或 {@code clientAuth} 取值非法
     */
    public static SslContext createIfEnabled(TlsConfig config, String label, List<String> alpnProtocols) {
        if (config == null) {
            return null;
        }
        File certFile = requireReadableFile(config.getCertFile(), "certFile", label);
        File keyFile = requireReadableFile(config.getKeyFile(), "keyFile", label);
        String keyPassword = blankToNull(config.getKeyPassword());
        ClientAuth clientAuth = resolveClientAuth(config.getClientAuth(), label);

        SslContextBuilder builder = SslContextBuilder.forServer(certFile, keyFile, keyPassword)
                // 显式指定 JDK 实现：本模块只声明了 netty-handler（没有 netty-tcnative），
                // 写死它可以避免"依赖变了一个版本之后实现悄悄换掉、而握手行为跟着变"。
                .sslProvider(SslProvider.JDK);
        if (clientAuth != ClientAuth.NONE) {
            // mTLS：必须同时给出"我信任哪些客户端 CA"，否则 Netty 会用默认信任库 ——
            // 那等于信任一堆与本服务无关的公共 CA，是配置错误而不是"宽松一点的默认值"。
            builder.clientAuth(clientAuth);
            builder.trustManager(requireReadableFile(config.getTrustCertFile(), "trustCertFile", label));
        }
        if (alpnProtocols != null && !alpnProtocols.isEmpty()) {
            builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                    ApplicationProtocolConfig.Protocol.ALPN,
                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                    ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                    alpnProtocols.toArray(new String[0])));
        }
        try {
            SslContext context = builder.build();
            EngineLogger.defaultLog.info("<{}> TLS 已启用：{}（clientAuth={}）", label,
                    config.getCertFile(), clientAuth.name().toLowerCase());
            return context;
        } catch (SSLException e) {
            // 走到这里说明文件存在、但内容不是 Netty 能读的证书/私钥（例如把 .p12 当 PEM 配了，
            // 或私钥不是 PKCS#8）。带上配置原文，让排查从"改哪个文件"开始。
            throw new IllegalStateException("<TlsContextFactory> " + label + " 的 TLS 配置无法装载（"
                    + config + "）：证书或私钥内容不是有效的 PEM（证书链要 "
                    + "-----BEGIN CERTIFICATE-----，私钥要 PKCS#8 的 -----BEGIN PRIVATE KEY-----）。"
                    + "根因: " + e, e);
        }
    }

    /**
     * 把 {@code clientAuth} 文本解析成 Netty 的枚举。
     * <p>
     * 未配（{@code null} / 空白）→ {@link ClientAuth#NONE}，即<b>不做 mTLS</b>（默认关闭）。
     * 非法值<b>抛异常而不是回退到 NONE</b>：写错一个字母就退化成"单向 TLS"的话，
     * 运维以为开了双向认证、实际没有，而这一点从任何外部观测都看不出来。
     */
    static ClientAuth resolveClientAuth(String raw, String label) {
        String value = blankToNull(raw);
        if (value == null) {
            return ClientAuth.NONE;
        }
        if ("none".equalsIgnoreCase(value)) {
            return ClientAuth.NONE;
        }
        if ("optional".equalsIgnoreCase(value)) {
            return ClientAuth.OPTIONAL;
        }
        if ("require".equalsIgnoreCase(value)) {
            return ClientAuth.REQUIRE;
        }
        throw new IllegalStateException("<TlsContextFactory> " + label + ".tls.clientAuth 取值非法：实际=" + raw
                + "，必须是 none / optional / require 之一（none = 默认，不做客户端证书校验）。");
    }

    /**
     * 校验"这个路径指向一个可读的文件"，否则抛异常。
     * <p>
     * <b>为什么要在这里挡而不是留给 Netty</b>：{@code SslContextBuilder.build()} 对不存在的路径
     * 也会抛，但消息里只有绝对路径、没有"这是哪个端点的哪个键"—— 多端点配置下
     * 得靠猜（见本仓库"报错必须带定位信息"的约定）。
     */
    private static File requireReadableFile(String path, String keyName, String label) {
        String value = blankToNull(path);
        if (value == null) {
            throw new IllegalStateException("<TlsContextFactory> " + label + ".tls." + keyName
                    + " 没配：写了 tls 块就必须给出证书与私钥的路径（PEM）。"
                    + "若要跑明文，请删掉整个 tls 块 —— 本引擎不会在 TLS 配置不完整时静默退回明文。");
        }
        File file = new File(value);
        if (!file.isFile() || !file.canRead()) {
            throw new IllegalStateException("<TlsContextFactory> " + label + ".tls." + keyName
                    + " 指向的文件不存在或不可读：" + file.getAbsolutePath()
                    + "（工作目录=" + System.getProperty("user.dir") + "）");
        }
        return file;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
