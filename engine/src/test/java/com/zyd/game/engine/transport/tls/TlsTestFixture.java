package com.zyd.game.engine.transport.tls;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * 引擎 TLS 用例的<b>自包含</b>证书测试样例：用例期用 {@code keytool} 现场生成一对自签证书，
 * 并把 PKCS12 里的私钥导出成 PKCS#8 PEM —— 也就是 {@code transport.yaml} 里
 * {@code certFile} / {@code keyFile} 指向的那种文件。
 *
 * <h2>为什么现场生成而不是往仓库里放证书</h2>
 * 密钥材料一旦提交进版本库就永久留在历史里（本仓库不是 git，但道理一样：文件会跟着部署包走）。
 * 而且"用例用的证书过期了"是这类用例最常见的失效方式 —— 现场生成可以把有效期写死在代码里
 * （{@link #VALIDITY_DAYS}），过期日不再是某个没人记得的日期。
 *
 * <h2>为什么用 keytool 而不是纯 Java</h2>
 * JDK 没有公开的"签发 X.509 证书"API（{@code sun.security.x509} 未导出到无名模块），
 * 而 {@code keytool} 就在 {@code java.home/bin} 下、必然可用。它只做"生成密钥对 + 自签证书"
 * 这一步，其余（导出 PEM、组装 JSSE 上下文）都在 Java 里做 —— 所以既不依赖 {@code openssl}，
 * 也不解析任何 keytool 的输出文本。
 *
 * <h2>缓存</h2>
 * 生成一次约 1 秒（两个 keytool 进程），<b>每个 JVM 只做一次</b>：
 * 由 {@link Holder} 的静态初始化保证（类初始化在 JVM 里线程安全且只发生一次）。
 * 输出目录是临时目录，JVM 退出后不保证还在 —— 所以本类只给用例用。
 *
 * <h2>并发约定</h2>
 * {@link Holder} 初始化完成后全部只读；{@link #jsseClientContext} 每次调用新建一个
 * {@code SSLContext}，调用方各自持有，无共享可变状态。
 */
public final class TlsTestFixture {

    private static final String SERVER_ALIAS = "server";
    private static final String CLIENT_ALIAS = "client";

    /** PKCS12 的库口令与私钥口令（JDK 18 起 PKCS12 的 keypass 必须等于 storepass）。 */
    private static final char[] PASSWORD = "changeit".toCharArray();

    /** 证书有效期（天）。写得足够长，避免"某天起用例开始失败"这种最难查的失效。 */
    private static final int VALIDITY_DAYS = 3650;

    /** keytool 的超时（秒）。超过就说明环境有问题，宁可失败也不要阻塞。 */
    private static final long KEYTOOL_TIMEOUT_SECONDS = 60;

    private TlsTestFixture() {
    }

    /** 服务端证书（PEM，自签，CN=localhost + SAN 含 127.0.0.1）。 */
    public static Path serverCert() {
        return Holder.SERVER_CERT;
    }

    /** 服务端私钥（PEM，PKCS#8，未加密）。 */
    public static Path serverKey() {
        return Holder.SERVER_KEY;
    }

    /**
     * 客户端证书（PEM，自签）。
     * <p>
     * <b>它同时充当 mTLS 用例里的"客户端 CA"</b>：自签证书自己就是信任锚，
     * 所以 {@code trustCertFile} 指到它即可让服务端信任持有该证书的客户端 ——
     * 不必再造一条"CA → 签发 → 导入"的链，那只是把"信任锚是自签证书"这件事写得更长。
     */
    public static Path clientCert() {
        return Holder.CLIENT_CERT;
    }

    /** 客户端私钥（PEM，PKCS#8，未加密）。 */
    public static Path clientKey() {
        return Holder.CLIENT_KEY;
    }

    /** 客户端证书库（含私钥 + 自签证书），供 mTLS 用例出示客户端证书。 */
    public static KeyStore clientKeyStore() {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(Holder.CLIENT_P12)) {
                store.load(in, PASSWORD);
            }
            return store;
        } catch (Exception e) {
            throw new IllegalStateException("加载客户端证书库失败：" + Holder.CLIENT_P12, e);
        }
    }

    /**
     * 建一个 JSSE 客户端上下文。
     * <p>
     * 用 JSSE（{@code SSLSocket}）而不是 Netty 的客户端：<b>独立实现</b>才能证明
     * "标准 TLS 客户端连得上"，也就更接近浏览器 —— Netty-to-Netty 时两边可能共享同一处
     * 错误理解（协议版本、ALPN、证书格式），于是"自己和自己握手成功"什么都证明不了。
     *
     * @param trustServerCert {@code true} = 信任本测试样例的服务端证书；
     *                        {@code false} = 用默认信任库（必然不信任它 → 握手应失败）
     * @param clientKeyStore  客户端证书库（mTLS 用）；{@code null} = 不出示客户端证书
     */
    public static SSLContext jsseClientContext(boolean trustServerCert, KeyStore clientKeyStore) {
        try {
            KeyManagerFactory kmf = null;
            if (clientKeyStore != null) {
                kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(clientKeyStore, PASSWORD);
            }
            TrustManagerFactory tmf =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            if (trustServerCert) {
                KeyStore trust = KeyStore.getInstance("PKCS12");
                trust.load(null, null);
                trust.setCertificateEntry(SERVER_ALIAS, readCertificate(serverCert()));
                tmf.init(trust);
            } else {
                // null = 用 JVM 默认信任库（公共 CA）。本测试样例的证书是自签的，必然不在里面。
                tmf.init((KeyStore) null);
            }
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf == null ? null : kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            return context;
        } catch (Exception e) {
            throw new IllegalStateException("构造 JSSE 客户端上下文失败", e);
        }
    }

    /** 把 PEM 证书读成 {@code X509Certificate}（自签证书自己就是信任锚）。 */
    private static java.security.cert.Certificate readCertificate(Path pemFile) throws Exception {
        String text = new String(Files.readAllBytes(pemFile), StandardCharsets.US_ASCII)
                .replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .trim();
        byte[] der = Base64.getMimeDecoder().decode(text);
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    private static byte[] certificateOf(Path p12, String alias) throws Exception {
        return loadStore(p12).getCertificate(alias).getEncoded();
    }

    private static byte[] privateKeyOf(Path p12, String alias) throws Exception {
        // SunRsaSign 的 PrivateKey.getEncoded() 恒为 PKCS#8（这就是 PEM 里要的格式）。
        PrivateKey key = (PrivateKey) loadStore(p12).getKey(alias, PASSWORD);
        return key.getEncoded();
    }

    private static KeyStore loadStore(Path p12) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p12)) {
            store.load(in, PASSWORD);
        }
        return store;
    }

    /** 写 PEM，返回写出的路径（便于在静态初始化里一行一个）。 */
    private static Path writePem(Path target, String label, byte[] der) throws IOException {
        String base64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        Files.writeString(target, "-----BEGIN " + label + "-----\n" + base64
                + "\n-----END " + label + "-----\n", StandardCharsets.US_ASCII);
        return target;
    }

    private static void generateKeyPair(Path p12, String alias, String dname, String... extensions)
            throws Exception {
        List<String> args = new ArrayList<String>();
        Collections.addAll(args, "-genkeypair", "-alias", alias,
                "-keystore", p12.toString(), "-storetype", "PKCS12",
                "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD),
                "-keyalg", "RSA", "-keysize", "2048", "-validity", String.valueOf(VALIDITY_DAYS),
                "-dname", dname);
        for (String extension : extensions) {
            Collections.addAll(args, "-ext", extension);
        }
        runKeytool(args);
    }

    private static void runKeytool(List<String> args) throws Exception {
        List<String> command = new ArrayList<String>();
        command.add(Paths.get(System.getProperty("java.home"), "bin",
                isWindows() ? "keytool.exe" : "keytool").toString());
        command.addAll(args);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(KEYTOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("keytool 超时未退出：" + command);
        }
        if (process.exitValue() != 0) {
            // keytool 的失败原因只在自己输出里，必须带出来 —— 否则只剩"生成失败"四个字。
            throw new IllegalStateException("keytool 失败 exit=" + process.exitValue()
                    + "：" + command + System.lineSeparator() + output);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 保证"每个 JVM 只生成一次"的静态持有者（类初始化只发生一次）。 */
    private static final class Holder {
        static final Path SERVER_CERT;
        static final Path SERVER_KEY;
        static final Path CLIENT_CERT;
        static final Path CLIENT_KEY;
        static final Path CLIENT_P12;

        static {
            try {
                Path dir = Files.createTempDirectory("engine-tls-fixture");
                Path serverP12 = dir.resolve("server.p12");
                Path clientP12 = dir.resolve("client.p12");
                generateKeyPair(serverP12, SERVER_ALIAS, "CN=localhost",
                        "SAN=dns:localhost,ip:127.0.0.1");
                generateKeyPair(clientP12, CLIENT_ALIAS, "CN=test-client",
                        "KU=digitalSignature", "EKU=clientAuth");

                SERVER_CERT = writePem(dir.resolve("server.crt"), "CERTIFICATE",
                        certificateOf(serverP12, SERVER_ALIAS));
                SERVER_KEY = writePem(dir.resolve("server.key"), "PRIVATE KEY",
                        privateKeyOf(serverP12, SERVER_ALIAS));
                CLIENT_CERT = writePem(dir.resolve("client.crt"), "CERTIFICATE",
                        certificateOf(clientP12, CLIENT_ALIAS));
                CLIENT_KEY = writePem(dir.resolve("client.key"), "PRIVATE KEY",
                        privateKeyOf(clientP12, CLIENT_ALIAS));
                CLIENT_P12 = clientP12;
            } catch (Exception e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }
}
