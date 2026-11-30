package com.zyd.game.engine.transport.tls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;

import org.junit.Test;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;

/**
 * 守住 {@link TlsContextFactory} 的<b>配置校验</b>：TLS 的每一条配置错误都必须是
 * <b>启动期可见的失败</b>，而不是"打一行日志然后跑明文"。
 *
 * <p>
 * <b>为什么这是本组用例里最重要的一条</b>：这条是 TLS 的红线。
 * {@code tls} 块写错了却继续跑，结果就是"以为加密了、其实在明文传凭据" ——
 * 从外部完全看不出来（端口开着、请求也能回），比"起不来"危险得多。
 *
 * <p>
 * <b>覆盖范围（不要高估）</b>：本类只覆盖"配置 → 上下文"这一跳，<b>不绑端口</b>、
 * 不发起任何连接。"真的能握手、真的能回包"由
 * {@link TlsTransportRoundTripTest} 用真实 socket 覆盖。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code createIfEnabled} 里 {@code config == null}
 * 之外的分支改成"打 WARN 后返回 null" → {@link #blankTlsBlockFailsInsteadOfFallingBackToPlaintext}
 * 与 {@link #missingCertFileFailsVisibly} 等全部失败（本该抛异常却拿到 null）；
 * 把 {@code resolveClientAuth} 的非法值分支改成"回退 NONE" →
 * {@link #illegalClientAuthFailsVisibly} 失败。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；本类不碰系统属性、不起引擎，证书测试样例由
 * {@link TlsTestFixture} 在首次访问时生成一次。
 */
public class TlsContextFactoryTest {

    private static final String LABEL = "transportEngines[0]";

    /** 没配 {@code tls} 块 → 明文：返回 {@code null}，调用方不往管线里插 SslHandler。 */
    @Test
    public void absentConfigMeansPlaintext() {
        assertNull("没配 tls 块必须是明文（返回 null），而不是一个默认上下文",
                TlsContextFactory.createIfEnabled(null, LABEL, TlsContextFactory.NO_ALPN));
    }

    /**
     * <b>红线</b>：写了 {@code tls} 块但一个键都没填 → 抛异常，<b>绝不退回明文</b>。
     * <p>
     * 这是"配了 TLS 实际跑明文"最容易发生的形态：有人先把块加上、打算待会儿再填路径。
     */
    @Test
    public void blankTlsBlockFailsInsteadOfFallingBackToPlaintext() {
        try {
            TlsContextFactory.createIfEnabled(new TlsConfig(), LABEL, TlsContextFactory.NO_ALPN);
            fail("写了 tls 块但没配证书时必须抛异常，而不是静默退回明文");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是哪个键缺了：" + e.getMessage(), e.getMessage().contains("certFile"));
        }
    }

    /** 缺 {@code keyFile}（只配了 certFile）→ 抛异常并指名 keyFile。 */
    @Test
    public void missingKeyFileFailsVisibly() {
        TlsConfig config = new TlsConfig();
        config.setCertFile(TlsTestFixture.serverCert().toString());
        try {
            TlsContextFactory.createIfEnabled(config, LABEL, TlsContextFactory.NO_ALPN);
            fail("缺 keyFile 时必须抛异常");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名 keyFile：" + e.getMessage(), e.getMessage().contains("keyFile"));
        }
    }

    /** 路径指向不存在的文件 → 抛异常，且消息里带上<b>绝对路径</b>（多端点配置下要能定位是哪个端点）。 */
    @Test
    public void missingFileOnDiskFailsVisibly() {
        Path missing = TlsTestFixture.serverCert().getParent().resolve("no-such-cert.crt");
        TlsConfig config = new TlsConfig();
        config.setCertFile(missing.toString());
        config.setKeyFile(TlsTestFixture.serverKey().toString());
        try {
            TlsContextFactory.createIfEnabled(config, LABEL, TlsContextFactory.NO_ALPN);
            fail("证书文件不存在时必须抛异常");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须带上绝对路径：" + e.getMessage(),
                    e.getMessage().contains(missing.toAbsolutePath().toString()));
            assertTrue("异常消息必须指名是哪个端点的哪个键：" + e.getMessage(),
                    e.getMessage().contains(LABEL) && e.getMessage().contains("certFile"));
        }
    }

    /** 合法的 PEM 证书 + 私钥 → 建出上下文（TLS 真的可用，而不是"只是不报错"）。 */
    @Test
    public void validPemPairBuildsServerContext() {
        TlsConfig config = new TlsConfig();
        config.setCertFile(TlsTestFixture.serverCert().toString());
        config.setKeyFile(TlsTestFixture.serverKey().toString());
        SslContext context = TlsContextFactory.createIfEnabled(config, LABEL, TlsContextFactory.ALPN_HTTP_1_1);
        assertNotNull("合法的 PEM 必须能建出 SslContext", context);
        assertTrue("服务端上下文必须可用", context.isServer());
    }

    /** {@code clientAuth} 不配 = {@code none} = <b>不做 mTLS</b>（加密相关能力默认关闭）。 */
    @Test
    public void clientAuthDefaultsToNone() {
        assertEquals("不配 clientAuth 必须是 NONE", ClientAuth.NONE,
                TlsContextFactory.resolveClientAuth(null, LABEL));
        assertEquals("空白也必须是 NONE", ClientAuth.NONE,
                TlsContextFactory.resolveClientAuth("   ", LABEL));
        assertEquals("显式写 none 必须是 NONE", ClientAuth.NONE,
                TlsContextFactory.resolveClientAuth("none", LABEL));
        assertEquals("大小写不敏感", ClientAuth.NONE,
                TlsContextFactory.resolveClientAuth("NONE", LABEL));
    }

    /** {@code optional} / {@code require} 各自解析成对应的 Netty 枚举。 */
    @Test
    public void clientAuthValuesAreParsed() {
        assertEquals(ClientAuth.OPTIONAL, TlsContextFactory.resolveClientAuth("optional", LABEL));
        assertEquals(ClientAuth.REQUIRE, TlsContextFactory.resolveClientAuth("require", LABEL));
    }

    /**
     * {@code clientAuth} 写错 → 抛异常并列出合法取值。
     * <p>
     * <b>为什么不能回退到 none</b>：写错一个字母就退化成"单向 TLS"的话，
     * 运维以为开了双向认证、实际没有 —— 而这一点从任何外部观测都看不出来。
     */
    @Test
    public void illegalClientAuthFailsVisibly() {
        try {
            TlsContextFactory.resolveClientAuth("yes", LABEL);
            fail("clientAuth 取值非法时必须抛异常，而不是回退到 none");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须带上非法值：" + e.getMessage(), e.getMessage().contains("yes"));
            assertTrue("异常消息必须列出合法取值：" + e.getMessage(),
                    e.getMessage().contains("none") && e.getMessage().contains("require"));
        }
    }

    /**
     * 开了 mTLS 却没给 {@code trustCertFile} → 抛异常。
     * <p>
     * <b>为什么不给个默认值</b>：Netty 不给 {@code trustManager} 时会用默认信任库 ——
     * 那等于"信任一堆与本服务无关的公共 CA"，是配置错误，不是宽松一点的默认值。
     */
    @Test
    public void mtlsWithoutTrustCertFileFailsVisibly() {
        TlsConfig config = new TlsConfig();
        config.setCertFile(TlsTestFixture.serverCert().toString());
        config.setKeyFile(TlsTestFixture.serverKey().toString());
        config.setClientAuth("require");
        try {
            TlsContextFactory.createIfEnabled(config, LABEL, TlsContextFactory.NO_ALPN);
            fail("clientAuth=require 却没配 trustCertFile 时必须抛异常");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名 trustCertFile：" + e.getMessage(),
                    e.getMessage().contains("trustCertFile"));
        }
    }

    /** {@link TlsConfig#toString()} 不得带出私钥口令（配置对象常被顺手打进日志）。 */
    @Test
    public void toStringDoesNotLeakKeyPassword() {
        TlsConfig config = new TlsConfig();
        config.setKeyPassword("super-secret");
        assertTrue("toString 不能出现口令明文：" + config, !config.toString().contains("super-secret"));
    }
}
