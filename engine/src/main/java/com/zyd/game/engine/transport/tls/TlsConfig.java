package com.zyd.game.engine.transport.tls;

/**
 * 一个端点的 TLS 配置（{@code transport.yaml} 里 {@code transportEngines[].tls} 那一段的
 * YAML 形状）。
 *
 * <h2>默认是关闭的</h2>
 * <b>本类没有任何"默认开启"的字段</b>：{@code transportEngines} 的某一项<b>不写</b>
 * {@code tls} 块时，{@code TransportManager} 构造出来的端点里 {@code tls} 就是
 * {@code null} —— 那条端点跑<b>明文</b>。要加密必须显式写出这一段。
 * <p>
 * 这是本仓库对加密功能的统一约定（2026-10-14 用户拍板）：<b>凡是加密相关的能力一律默认关闭</b>，
 * 包括 TLS、mTLS（{@link #clientAuth} 默认 {@code none}）以及将来的 UDP AEAD。
 * 判据：默认值必须是"不加密也能跑"，否则升级一次部署就会因为"少配一个键"而起不来
 * （本仓库已两次踩到"未配置就 NPE"的启动失败）。
 *
 * <h2>块存在即启用（不设 enabled 开关）</h2>
 * 写了 {@code tls} 块就是要加密。<b>没有"配了 TLS 实际跑明文"这条路径</b>：
 * {@link #certFile} / {@link #keyFile} 缺失或不可读都会在<b>启动期</b>抛
 * {@code IllegalStateException} 并指名路径（见 {@link TlsContextFactory}）。
 * 少一个旋钮的收益是"配置读起来只有一种解释"。
 *
 * <h2>为什么是 PEM 而不是 keystore</h2>
 * 证书与私钥分两个文件（PEM 是运维与 nginx / CA 签发流程的通用形状），
 * 私钥是 PKCS#8（{@code -----BEGIN PRIVATE KEY-----}）。要转成 keystore 的部署方
 * 自己 {@code keytool -import} 即可；反过来（keystore → PEM）才是麻烦的那一步。
 *
 * <h2>并发约定</h2>
 * 纯数据对象，由 SnakeYAML 在<b>配置加载期单线程</b>填充，之后只读（引擎构造期读一次）。
 * 不加锁；不要在多线程里改它。
 *
 * @see TlsContextFactory
 */
public class TlsConfig {

    /** 证书链（PEM）。<b>必填</b>。 */
    private String certFile;

    /** 私钥（PEM，PKCS#8）。<b>必填</b>。 */
    private String keyFile;

    /** 私钥口令；{@code null} / 空白 = 私钥未加密（最常见的 PEM 形状）。 */
    private String keyPassword;

    /**
     * 客户端证书要求：{@code none}（默认）/ {@code optional} / {@code require}。
     * <p>
     * <b>默认 {@code none} = 不做 mTLS</b>：只出示服务端证书（普通单向 TLS，浏览器打开
     * {@code https://} 就是这个过程）。{@code require} 才是双向认证 —— 客户端也要出示证书，
     * 没有证书的机器连不上。
     * <p>
     * 用 {@code String} 而不是枚举：SnakeYAML 绑定枚举时对大小写与非法值都不友好，
     * 而这里需要一条<b>能直接照抄的</b>错误消息（"必须是 none|optional|require 之一，实际=…"），
     * 见 {@link TlsContextFactory}。
     */
    private String clientAuth;

    /** 客户端证书的信任根（PEM，可含多条证书）。{@link #clientAuth} 非 {@code none} 时<b>必填</b>。 */
    private String trustCertFile;

    public String getCertFile() {
        return certFile;
    }

    public void setCertFile(String certFile) {
        this.certFile = certFile;
    }

    public String getKeyFile() {
        return keyFile;
    }

    public void setKeyFile(String keyFile) {
        this.keyFile = keyFile;
    }

    public String getKeyPassword() {
        return keyPassword;
    }

    public void setKeyPassword(String keyPassword) {
        this.keyPassword = keyPassword;
    }

    public String getClientAuth() {
        return clientAuth;
    }

    public void setClientAuth(String clientAuth) {
        this.clientAuth = clientAuth;
    }

    public String getTrustCertFile() {
        return trustCertFile;
    }

    public void setTrustCertFile(String trustCertFile) {
        this.trustCertFile = trustCertFile;
    }

    /**
     * 诊断用文本；<b>不含口令</b>（配置对象的 toString 常被顺手打进日志，
     * 把 {@link #keyPassword} 带出去就等于把私钥口令写进日志文件）。
     */
    @Override
    public String toString() {
        return "TlsConfig{certFile=" + certFile + ", keyFile=" + keyFile
                + ", keyPassword=" + (keyPassword == null || keyPassword.isEmpty() ? "(none)" : "(set)")
                + ", clientAuth=" + (clientAuth == null ? "none(default)" : clientAuth)
                + ", trustCertFile=" + trustCertFile + "}";
    }
}
