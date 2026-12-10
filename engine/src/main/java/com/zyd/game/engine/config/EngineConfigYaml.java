package com.zyd.game.engine.config;

import java.util.List;

import com.zyd.game.engine.transport.compression.CompressionConfig;
import com.zyd.game.engine.transport.tls.TlsConfig;
import com.zyd.game.engine.transport.udp.UdpConfig;
import com.zyd.game.engine.transport.kcp.KcpConfig;

/**
 * 类型安全的 YAML 配置 POJO。
 * 与 {@code config/} 下 5 个 YAML 文件的键一一映射（哪个文件拥有哪些顶层键见 {@link EngineConfigFile}），
 * 由 SnakeYAML 自动绑定。
 * <p>
 * <b>维护约定（改这个类之前必读）</b>：
 * <ul>
 *   <li><b>所有 setter 都是被 SnakeYAML 反射调用的</b>，在本模块的 Java 代码里<b>看不到直接调用点</b>。
 *       因此 IDE 会把它们标成"从未使用"—— 那是误报，<b>不要删</b>：
 *       删掉某个 setter 之后，对应配置项会静默退回字段默认值（不报错、不告警）。</li>
 *   <li>字段的初值就是"配置没写时的默认值"，同时也是 engine.yaml 的兜底值；
 *       配置是否"显式出现"由 {@code YamlHelper} 在合并阶段判断（键出现即生效），
 *       与字段值是否等于默认值无关。</li>
 *   <li>新增配置项时：加字段 + getter + setter 即可，合并逻辑不需要改（按 key 合并）。</li>
 * </ul>
 */
public class EngineConfigYaml {

    // ========== 基础配置 ==========
    private String host = "0.0.0.0";
    private int tcpServerPort = 61234;
    private int tcpInByteNumLimit = 8192;
    private int tcpMaxConnLimitPerIP = 10;
    private int tcpTotalMaxConnLimit = 10000;
    private boolean enableXtPBResponseWithSeq = false;

    /**
     * Netty IO（worker）线程数。<b>0 = 沿用 {@code ConfigConst.NIO_EVENT_LOOP_THREAD_NUM}</b>
     * （保持改造前行为）；正数 = 显式指定；负数 = 启动期失败（见 {@code EngineConfig#getIoWorkerThreads()}）。
     * <p>
     * 它只决定共享 event loop 组的<b>首次创建</b>：组是进程级共享的，
     * 第二个引擎传不同的值不会重建（只会告警），见 {@code TransportEventLoopGroups#acquire(int)}。
     */
    private int ioWorkerThreads = 0;

    /**
     * 优雅停服的宽限期（毫秒）。{@code 0}（默认）= 立即停服（与改造前一致）。
     * <p>
     * 大于 0 时，停服分两步：① 先停监听、并等"已入队的请求"排空（最多这么久）；
     * ② 再回滚命令链、关闭会话。它只影响停服时长，不影响协议与线格式。
     * <p>
     * <b>为什么默认 0</b>：升级一次部署不该因为多出一个等待而变慢；需要"给客户端发停服公告"
     * 或"把在途请求做完"的部署再显式打开。
     */
    private int shutdownDrainTimeoutMS = 0;

    /**
     * IP 白名单文件名（相对工作区目录；{@code null} = 没配）。
     * <p>
     * <b>2026-10-12 新增字段</b>：在此之前这两个名字只由 {@code EngineConfig.getConfigValueByKey("IPWhiteFile")}
     * 提供，而那个 switch 里写的是 {@code return null} —— 于是 {@code IPListConfig} 永远去读文件
     * {@code <工作区>/null}，<b>白名单/黑名单实际上一律为空</b>（只有一条 WARN 提示文件不存在）。
     * 现在它有了真正的配置来源。
     */
    private String ipWhiteFile;
    /** IP 黑名单文件名（相对工作区目录；{@code null} = 没配）。理由同 {@link #ipWhiteFile}。 */
    private String ipBlockFile;

    // ========== 会话配置 ==========
    private SessionConfig session = new SessionConfig();

    // ========== 打印控制 ==========
    private PrintConfig print = new PrintConfig();

    // ========== 观察者 ==========
    private ClassNameConfig serverObserver;

    // ========== 消息处理器工厂 ==========
    private MessageHandlerFactoryConfigYaml messageHandlerFactory;

    // ========== 管理通道（GM / admin） ==========
    private AdminConfig admin;

    // ========== 传输引擎 ==========
    /**
     * 传输引擎列表：每项是一个<b>监听端点</b>（引擎类型 + 端口）。
     *
     * <p>
     * <b>为什么是列表而不是单个类名</b>（2026-10-14 改）：单个类名只能表达"二选一"
     * （要么 TCP 要么 WebSocket），而实际需要的是"两种协议<b>同时</b>对外服务"。
     * 列表还顺带能表达"两个同协议引擎"（例如一个对外、一个对内）。
     *
     * <p>
     * {@code null} / 空列表 = <b>没配</b> → 单个 TCP 引擎、端口取 {@code tcpServerPort}，
     * 与改造前的行为一致（默认值不写在字段初值里，因为"没配"要落到另一个键上，
     * 见 {@code TransportManager#createTransportEngines}）。
     */
    private List<TransportEngineConfigYaml> transportEngines;

    // ========== 扩展工厂 ==========
    private ExtensionFactoryConfigYaml extensionFactory;

    // ======== Getters & Setters ========

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getTcpServerPort() { return tcpServerPort; }
    public void setTcpServerPort(int tcpServerPort) { this.tcpServerPort = tcpServerPort; }

    public int getTcpInByteNumLimit() { return tcpInByteNumLimit; }
    public void setTcpInByteNumLimit(int tcpInByteNumLimit) { this.tcpInByteNumLimit = tcpInByteNumLimit; }

    public int getTcpMaxConnLimitPerIP() { return tcpMaxConnLimitPerIP; }
    public void setTcpMaxConnLimitPerIP(int tcpMaxConnLimitPerIP) { this.tcpMaxConnLimitPerIP = tcpMaxConnLimitPerIP; }

    public int getTcpTotalMaxConnLimit() { return tcpTotalMaxConnLimit; }
    public void setTcpTotalMaxConnLimit(int tcpTotalMaxConnLimit) { this.tcpTotalMaxConnLimit = tcpTotalMaxConnLimit; }

    public int getIoWorkerThreads() { return ioWorkerThreads; }
    public void setIoWorkerThreads(int ioWorkerThreads) { this.ioWorkerThreads = ioWorkerThreads; }

    public int getShutdownDrainTimeoutMS() { return shutdownDrainTimeoutMS; }
    public void setShutdownDrainTimeoutMS(int shutdownDrainTimeoutMS) { this.shutdownDrainTimeoutMS = shutdownDrainTimeoutMS; }

    public boolean isEnableXtPBResponseWithSeq() { return enableXtPBResponseWithSeq; }
    public void setEnableXtPBResponseWithSeq(boolean enableXtPBResponseWithSeq) { this.enableXtPBResponseWithSeq = enableXtPBResponseWithSeq; }

    public String getIpWhiteFile() { return ipWhiteFile; }
    public void setIpWhiteFile(String ipWhiteFile) { this.ipWhiteFile = ipWhiteFile; }

    public String getIpBlockFile() { return ipBlockFile; }
    public void setIpBlockFile(String ipBlockFile) { this.ipBlockFile = ipBlockFile; }

    public SessionConfig getSession() { return session; }
    public void setSession(SessionConfig session) { this.session = session; }

    public PrintConfig getPrint() { return print; }
    public void setPrint(PrintConfig print) { this.print = print; }

    public ClassNameConfig getServerObserver() { return serverObserver; }
    public void setServerObserver(ClassNameConfig serverObserver) { this.serverObserver = serverObserver; }

    public MessageHandlerFactoryConfigYaml getMessageHandlerFactory() { return messageHandlerFactory; }
    public void setMessageHandlerFactory(MessageHandlerFactoryConfigYaml messageHandlerFactory) { this.messageHandlerFactory = messageHandlerFactory; }

    public AdminConfig getAdmin() { return admin; }
    public void setAdmin(AdminConfig admin) { this.admin = admin; }

    public List<TransportEngineConfigYaml> getTransportEngines() { return transportEngines; }
    public void setTransportEngines(List<TransportEngineConfigYaml> transportEngines) { this.transportEngines = transportEngines; }

    public ExtensionFactoryConfigYaml getExtensionFactory() { return extensionFactory; }
    public void setExtensionFactory(ExtensionFactoryConfigYaml extensionFactory) { this.extensionFactory = extensionFactory; }

    // ========== 内部配置类 ==========

    /**
     * 会话相关配置
     */
    public static class SessionConfig {
        private int validateTimeoutMS = 10000;
        private int idleStartTimeS = 7200;
        private int idleEventPeriodMS = 10000;
        private int idleKickoutTimeS = 10800;

        public int getValidateTimeoutMS() { return validateTimeoutMS; }
        public void setValidateTimeoutMS(int validateTimeoutMS) { this.validateTimeoutMS = validateTimeoutMS; }

        public int getIdleStartTimeS() { return idleStartTimeS; }
        public void setIdleStartTimeS(int idleStartTimeS) { this.idleStartTimeS = idleStartTimeS; }

        public int getIdleEventPeriodMS() { return idleEventPeriodMS; }
        public void setIdleEventPeriodMS(int idleEventPeriodMS) { this.idleEventPeriodMS = idleEventPeriodMS; }

        public int getIdleKickoutTimeS() { return idleKickoutTimeS; }
        public void setIdleKickoutTimeS(int idleKickoutTimeS) { this.idleKickoutTimeS = idleKickoutTimeS; }
    }

    /**
     * 日志打印控制。
     * <p>
     * <b>只有 {@code output} 与 {@code pingPongOutput} 会被读</b>（{@code AbstractTransportEngine.sendResponse}
     * 的 debug 日志）。过去还有 {@code validInput} / {@code dropInput} 两个键，但它们<b>零调用点</b>：
     * 入站日志现在由 {@code AbstractInboundHandler} 按 <b>trace 级别</b>控制，不再看配置。
     * 2026-10-13 把那两个键删掉（连同 {@code EngineConfig} 的 getter 与 switch case）——
     * 留着它们的后果是"照配置改了没有任何效果"，而模板里看起来完全正常。
     */
    public static class PrintConfig {
        private boolean output = true;
        private boolean pingPongOutput = true;

        public boolean isOutput() { return output; }
        public void setOutput(boolean output) { this.output = output; }

        public boolean isPingPongOutput() { return pingPongOutput; }
        public void setPingPongOutput(boolean pingPongOutput) { this.pingPongOutput = pingPongOutput; }
    }

    /**
     * 类名配置（用于 className 属性）
     */
    public static class ClassNameConfig {
        private String className;

        public String getClassName() { return className; }
        public void setClassName(String className) { this.className = className; }
    }

    /**
     * 一个监听端点：用哪个传输引擎 + 绑哪个端口 + 要不要 TLS。
     *
     * <p>
     * <b>{@code className} 可空</b>（与单个类名时代的默认一致）：空白 = 默认
     * {@code TCPNettyEngine}。
     *
     * <p>
     * <b>{@code port} 必填</b>：<b>没写</b>（{@code null}）会在启动期失败并指名是列表里的第几项；
     * {@code 0} 是合法值（由 OS 分配临时端口）。用 {@code Integer} 而不是 {@code int} 就是为了
     * 区分这两种情况 —— 两个引擎都回落到同一个 {@code tcpServerPort} 会让第二个在
     * {@code bind()} 时报 {@code Address already in use}，那个报错看不出是配置问题
     * （见 {@code TransportManager}）。
     *
     * <p>
     * <b>{@code tls} 可空，且默认就是空</b>：{@code null} = 该端点跑<b>明文</b>。
     * 加密相关的能力一律默认关闭（见 {@link com.zyd.game.engine.transport.tls.TlsConfig}）；
     * 写了这一段就是要加密，证书配错会在<b>启动期</b>失败，不会静默退回明文。
     */
    public static class TransportEngineConfigYaml {
        private String className;
        /**
         * 端口。
         * <p>
         * <b>必须是 {@code Integer} 而不是 {@code int}</b>：{@code null}（键没写）与
         * {@code 0}（显式写了 0 = 让 OS 分配临时端口）语义<b>不同</b> —— 前者是配置错误、
         * 后者是合法值。用 {@code int} 的话两者都是 0，于是"漏写端口"会静默变成
         * "随机端口"，服务端起在一个客户端连不上的端口上。
         */
        private Integer port;
        /** TLS 配置；{@code null} = 明文（默认）。 */
        private TlsConfig tls;
        /**
         * UDP 端点选项（{@code transportEngines[].udp} 那一段）；{@code null} = 没写。
         * <p>
         * <b>只对 UDP 端点有意义</b>：配在 TCP / WebSocket 端点上会在启动期失败
         * （{@code TransportManager} 校验），否则就是"配了不生效"，而两个端点的配置形状
         * 看起来一模一样。嵌套键不登记进 {@link EngineConfigFile} —— 归属随顶层键
         * {@code transportEngines} 走（与 {@code tls} 同一个规则）。
         */
        private UdpConfig udp;

        /**
         * KCP 端点选项（{@code transportEngines[].kcp} 那一段）；{@code null} = 没写。
         * <p>
         * <b>只对 KCP 端点有意义</b>：配在别的端点上会在启动期失败
         * （{@code TransportManager} 校验）。嵌套键不登记进 {@link EngineConfigFile} ——
         * 归属随顶层键 {@code transportEngines} 走（与 {@code tls} / {@code udp} 同一规则）。
         */
        private KcpConfig kcp;

        /**
         * 出站压缩（{@code transportEngines[].compression} 那一段）；{@code null} = 不压（默认）。
         * <p>
         * <b>默认关闭</b>：不写这一段时出站字节与改造前逐字节一致。
         * 打开后仍只在"客户端用 103 发过请求"时生效（响应跟随请求）。
         * 嵌套键不登记进 {@link EngineConfigFile} —— 归属随顶层键 {@code transportEngines} 走。
         */
        private CompressionConfig compression;

        public String getClassName() { return className; }
        public void setClassName(String className) { this.className = className; }

        public Integer getPort() { return port; }
        public void setPort(Integer port) { this.port = port; }

        public TlsConfig getTls() { return tls; }
        public void setTls(TlsConfig tls) { this.tls = tls; }

        public UdpConfig getUdp() { return udp; }
        public void setUdp(UdpConfig udp) { this.udp = udp; }

        public KcpConfig getKcp() { return kcp; }
        public void setKcp(KcpConfig kcp) { this.kcp = kcp; }

        public CompressionConfig getCompression() { return compression; }
        public void setCompression(CompressionConfig compression) { this.compression = compression; }
    }

    /**
     * 管理通道（GM / admin）的配置。
     * <p>
     * <b>两个通道，各自独立开关（2026-10-13 定）</b>：
     * <ul>
     * <li><b>普通 admin</b>：{@code accessibleIpRegex} + {@code user} + {@code password}
     * 三者<b>全配齐</b>才启用；缺一个就一律拒绝（回 {@code UNACCESSIBLE_IP} +
     * {@code ADMIN_NOT_CONFIGURED}）。判据：配置缺失时"放开所有"才是危险方向。</li>
     * <li><b>superAdmin</b>：{@code superUserMd5} + {@code superPasswordMd5} 两者<b>全配齐</b>才启用，
     * 同样 fail-closed。这里比对的是 <b>MD5 十六进制串</b>（不是明文）—— 与既有实现一致，
     * 避免把明文口令写进配置与日志。</li>
     * </ul>
     * <b>为什么要这么改</b>：过去 superAdmin 的凭据是<b>硬编码在源码里的两个 MD5</b>，
     * 绕过 IP 白名单与配置文件里的账号密码，且能执行 {@code shutdown} / {@code reload_*}；
     * 而普通 admin 的三个键<b>根本读不到</b>（{@code getConfigValueByKey} 的 switch 里没有它们），
     * 于是"普通 admin 永远不可用、后门凭据永远可用"—— 正好是反的。
     */
    public static class AdminConfig {
        /** 普通 admin 允许的来源 IP 正则（{@code null} / 空 = 没配）。 */
        private String accessibleIpRegex;
        /** 普通 admin 账号（{@code null} / 空 = 没配）。 */
        private String user;
        /** 普通 admin 口令（{@code null} / 空 = 没配）。 */
        private String password;
        /** superAdmin 账号的 MD5 十六进制串（小写；{@code null} / 空 = 没配 = 该通道禁用）。 */
        private String superUserMd5;
        /** superAdmin 口令的 MD5 十六进制串（小写；{@code null} / 空 = 没配 = 该通道禁用）。 */
        private String superPasswordMd5;

        public String getAccessibleIpRegex() { return accessibleIpRegex; }
        public void setAccessibleIpRegex(String accessibleIpRegex) { this.accessibleIpRegex = accessibleIpRegex; }

        public String getUser() { return user; }
        public void setUser(String user) { this.user = user; }

        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }

        public String getSuperUserMd5() { return superUserMd5; }
        public void setSuperUserMd5(String superUserMd5) { this.superUserMd5 = superUserMd5; }

        public String getSuperPasswordMd5() { return superPasswordMd5; }
        public void setSuperPasswordMd5(String superPasswordMd5) { this.superPasswordMd5 = superPasswordMd5; }
    }

    /**
     * 消息处理器工厂配置（YAML版）
     */
    public static class MessageHandlerFactoryConfigYaml {
        private List<HandlerItem> handlers;

        public List<HandlerItem> getHandlers() { return handlers; }
        public void setHandlers(List<HandlerItem> handlers) { this.handlers = handlers; }

        public static class HandlerItem {
            private int type;
            private String clazz;
            private int requestMsgInputType;

            public int getType() { return type; }
            public void setType(int type) { this.type = type; }

            public String getClazz() { return clazz; }
            public void setClazz(String clazz) { this.clazz = clazz; }

            public int getRequestMsgInputType() { return requestMsgInputType; }
            public void setRequestMsgInputType(int requestMsgInputType) { this.requestMsgInputType = requestMsgInputType; }
        }
    }

    /**
     * 扩展工厂配置（YAML版）
     */
    public static class ExtensionFactoryConfigYaml {
        private ClassNameConfig observer;
        private List<ExtensionItem> extensions;

        public ClassNameConfig getObserver() { return observer; }
        public void setObserver(ClassNameConfig observer) { this.observer = observer; }

        public List<ExtensionItem> getExtensions() { return extensions; }
        public void setExtensions(List<ExtensionItem> extensions) { this.extensions = extensions; }

        public static class ExtensionItem {
            private int id;
            private String className;

            public int getId() { return id; }
            public void setId(int id) { this.id = id; }

            public String getClassName() { return className; }
            public void setClassName(String className) { this.className = className; }
        }
    }
}