package com.zyd.game.engine.config;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import java.util.List;
import java.util.Collections;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import com.zyd.game.engine.util.PathHelper;
import com.zyd.game.engine.util.YamlHelper;

/**
 * 游戏服务器引擎配置：把<b>多个</b> YAML 文件按固定层序合并后绑定成 {@link EngineConfigYaml}。
 * <p>
 * 配置加载优先级（后者覆盖前者，按<b>键</b>覆盖：键出现才生效）：
 * <ol>
 *   <li>默认值（{@link EngineConfigYaml} 字段初值）；</li>
 *   <li><b>配置目录</b>（{@code com.zyd.game.engine.configPath}，默认 {@code ./config/}）
 *       下的 5 个文件：{@code engine.yaml} + 每个子系统一个
 *       （{@link EngineConfigFile} 是"哪个文件拥有哪些键"的唯一来源）；</li>
 *   <li><b>工作区目录</b>（{@code com.zyd.game.engine.workspaceConfigPath} 的父目录）
 *       下的<b>同名</b>文件 —— 每个文件各自可覆盖，这就是"分文件 + 各自覆盖"；</li>
 *   <li>{@code workspace.yaml}（<b>旧版单文件覆盖</b>）—— <b>2026-10-26 起只要存在就启动失败</b>，
 *       报错里写明该拆到哪几个文件；不再"生效 + 告警"（理由见下面第 2 步的注释）。</li>
 * </ol>
 *
 * <p>
 * <b>为什么合并顺序不影响结果</b>：各文件拥有的顶层键两两不交（由 {@link EngineConfigFile}
 * 保证，{@code EngineConfigFileTest} 守着），所以先合并谁、后合并谁都不会改变最终值。
 * 反过来，把某段配置写进<b>不属于它</b>的文件是<b>启动失败</b>（2026-10-26 由"生效 + 告警"改），
 * 报错同时点名放错的文件、那个键、以及它该去的文件 —— 归属表是"读配置的人一眼看出边界"的唯一依据。
 *
 * <p>
 * <b>为什么还认 {@code workspace.yaml}</b>：升级前的部署把覆盖项都写在它里面。
 * 直接不再读它，等于让那些覆盖<b>静默失效</b>（现象是"改了配置没生效"），
 * 所以它作为最后一层保留，并在生效时告警建议改成同名分文件覆盖。
 * <b>失效条件</b>：等确认所有部署都改成分文件覆盖后，这一层可以删。
 *
 * <p>
 * <b>并发约定</b>：构造期只解析路径（不读文件），{@code _executeOnce()} 才真正读盘；
 * 读到的值绑定成不可变使用的 {@link EngineConfigYaml}。本类按 {@link Command} 的单次语义使用。
 */
public class EngineConfig extends Command {

    /** 配置目录的默认值（可用系统属性覆盖）。 */
    private static final String DEFAULT_CONFIG_DIR = "./config/";
    /** 旧版单文件覆盖的文件名（见类注释）。 */
    private static final String LEGACY_WORKSPACE_FILE = "workspace.yaml";

    /** 基础配置目录（以分隔符结尾）。 */
    private final String configDir;
    /** 工作区目录（以分隔符结尾）：同名文件覆盖配置目录里的对应文件。 */
    private final String workspaceConfigDir;
    /** 旧版单文件覆盖的完整路径（{@code workspace.yaml}）。 */
    private final String legacyWorkspaceFilePath;

    private EngineConfigYaml engineConfig;
    private IPListConfig ipWhiteListConfig;
    private IPListConfig ipBlockListConfig;

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.CONFIG;
    }

    public EngineConfig() {
        this.configDir = normalizeDir(
                PathHelper.getPathFromSystemProperty(SystemPropertyKeys.CONFIG_PATH, DEFAULT_CONFIG_DIR));
        this.legacyWorkspaceFilePath = PathHelper.getPathFromSystemProperty(
                SystemPropertyKeys.WORKSPACE_CONFIG_PATH, DEFAULT_CONFIG_DIR + LEGACY_WORKSPACE_FILE);
        this.workspaceConfigDir = normalizeDir(new File(legacyWorkspaceFilePath).getParent());
    }

    /** 补上结尾分隔符，使 {@code dir + fileName} 拼接稳定（配置里写不写结尾斜杠都行）。 */
    private static String normalizeDir(String dir) {
        if (dir == null || dir.isEmpty()) {
            return DEFAULT_CONFIG_DIR;
        }
        if (dir.endsWith("/") || dir.endsWith("\\")) {
            return dir;
        }
        return dir + File.separator;
    }

    @Override
    protected void _executeOnce() {
        // 1. 逐文件合并：每个文件先取配置目录，再用工作区目录里的同名文件覆盖。
        Map<String, Object> merged = new LinkedHashMap<String, Object>();
        for (EngineConfigFile file : EngineConfigFile.values()) {
            Map<String, Object> baseValues = YamlHelper.loadYamlMap(configDir + file.fileName());
            Map<String, Object> workspaceValues = YamlHelper.loadYamlMap(workspaceConfigDir + file.fileName());
            failOnForeignKeys(file, baseValues, configDir);
            failOnForeignKeys(file, workspaceValues, workspaceConfigDir);
            merged = YamlHelper.deepMerge(merged, baseValues);
            merged = YamlHelper.deepMerge(merged, workspaceValues);
        }

        // 2. 旧版单文件覆盖（workspace.yaml）：2026-10-26 起**启动失败**，不再"生效 + 告警"。
        //    三个方向里只有失败不会丢配置：继续读 = 与"配置按文件划分归属"自相矛盾（用户已拍板
        //    不再考虑旧部署）；静默不读 = 那些覆盖凭空消失，现象是"改了配置没生效"；
        //    失败则把"该搬什么、搬到哪"直接写在报错里。
        Map<String, Object> legacyValues = YamlHelper.loadYamlMap(legacyWorkspaceFilePath);
        if (legacyValues != null && !legacyValues.isEmpty()) {
            throw new IllegalStateException("<EngineConfig> " + legacyWorkspaceFilePath
                    + " 是旧版单文件覆盖，已不再支持（2026-10-26 起由\"生效 + 告警\"改为启动失败）。"
                    + " 请按归属拆到工作区目录 " + workspaceConfigDir + " 下的同名文件："
                    + " engine.yaml（网络/会话/打印）/ observer.yaml（serverObserver）"
                    + " / transport.yaml（transportEngines）/ handler.yaml（messageHandlerFactory、admin）"
                    + " / extension.yaml（extensionFactory）。本次检测到 "
                    + legacyValues.size() + " 个顶层键：" + legacyValues.keySet());
        }

        // 3. 一次性绑定：未知键让 bind 直接抛（拼错的键不会静默消失）。
        this.engineConfig = YamlHelper.bind(merged, EngineConfigYaml.class);

        // 4. 加载 IP 黑白名单（文件名来自基础配置的 ipWhiteFile / ipBlockFile，相对工作区目录）
        this.ipWhiteListConfig = new IPListConfig(workspaceConfigDir, engineConfig.getIpWhiteFile());
        this.ipBlockListConfig = new IPListConfig(workspaceConfigDir, engineConfig.getIpBlockFile());
    }

    /**
     * 某个文件里出现了"属于别人"的键 → <b>启动失败</b>。
     * <p>
     * <b>为什么是失败而不是告警</b>（2026-10-26 改，用户拍板：不再考虑旧部署的兼容）：
     * 配置拆成 5 个文件之后，"哪个键归哪个文件"是唯一能让读配置的人一眼看出边界的依据
     * （见 {@link EngineConfigFile}）。放错文件还能生效的话，这个边界只存在于文档里，
     * 而告警在真实部署里等价于没有 —— 下一个人照着自己那份文件改，改的是另一份的内容。
     * <p>
     * <b>为什么不认识的键不在这里报</b>：那是 {@link YamlHelper#bind} 的活（它查得更深，
     * 会递归到嵌套键与列表元素，并给出完整路径与该层合法键）。这里只管"已知键放错文件"。
     */
    private static void failOnForeignKeys(EngineConfigFile file, Map<String, Object> values, String dir) {
        if (values == null || values.isEmpty()) {
            return;
        }
        for (String key : values.keySet()) {
            EngineConfigFile owner = EngineConfigFile.ownerOf(key);
            if (owner == null || owner == file) {
                continue;
            }
            throw new IllegalStateException("<EngineConfig> " + dir + file.fileName() + " 里的 " + key
                    + " 属于 " + owner.fileName() + "（" + owner.description() + "），请挪到那个文件。"
                    + " 配置按文件划分归属，放错文件不会被接受（2026-10-26 起由告警改为失败）。");
        }
    }

    @Override
    protected void _rollbackOnce() {
        // nothing to do
    }

    // ========== 公共访问接口（保持兼容性） ==========
    /*
      2026-10-13 删掉三个零调用点的访问器：getConfigDir / getWorkspaceConfigDir /
      getLegacyWorkspaceFilePath。它们只暴露内部路径，全仓（含 上游工程）没有任何调用方 ——
      留着它们就等于留了三个"看起来是 API、其实没人用"的入口（与 A2 删 IServerEngine 同一个判据）。
      需要目录时请在类内部用字段；外部要覆盖配置，用系统属性或工作区目录里的同名文件。
      本类"配置项有没有人读"由 config/ConfigWiringGuardTest 守住。
    */

    public String getServerObserverClassName() {
        return engineConfig.getServerObserver() != null ? engineConfig.getServerObserver().getClassName() : null;
    }

    /**
     * 配置里声明的<b>监听端点列表</b>（{@code transport.yaml} 的 {@code transportEngines}）。
     * <p>
     * <b>没配时返回空列表，而不是"替调用方补一个默认项"</b>：默认值（单个 TCP 引擎 +
     * {@code tcpServerPort}）是<b>传输层</b>的决定，放在 {@code TransportManager} 里 ——
     * 那里才知道"引擎类型 → 构造器"的规则。这里只回答"配置里写了什么"。
     *
     * @return 非 {@code null}；未配置时为空列表
     */
    public List<EngineConfigYaml.TransportEngineConfigYaml> getTransportEngines() {
        List<EngineConfigYaml.TransportEngineConfigYaml> configured = engineConfig.getTransportEngines();
        return configured == null ? Collections.<EngineConfigYaml.TransportEngineConfigYaml>emptyList() : configured;
    }

    /**
     * 消息处理器工厂配置的 <b>YAML 原样</b>。
     * <p>
     * <b>为什么返回 YAML 而不是转换后的 POJO</b>：转换后的类型（{@code MessageHandlerFactoryConfig}）
     * 描述的是"处理器"，属于 {@code handler} 子系统。让 {@code config} 去构造它，
     * 就形成 {@code config <-> handler} 的包级双向依赖（2026-10-10 消除）。
     * 现在的分工是：{@code config} 只负责"把 YAML 读进来"，各子系统把属于自己的那一段
     * 转成自己的运行期形状（见 {@code MessageHandlerFactoryConfig.fromYaml}）。
     */
    public EngineConfigYaml.MessageHandlerFactoryConfigYaml getMessageHandlerFactoryYaml() {
        return engineConfig.getMessageHandlerFactory();
    }

    /** 扩展工厂配置的 YAML 原样。理由同 {@link #getMessageHandlerFactoryYaml()}。 */
    public EngineConfigYaml.ExtensionFactoryConfigYaml getExtensionFactoryYaml() {
        return engineConfig.getExtensionFactory();
    }

    /**
     * 管理通道（GM / admin）配置；整段未配置时返回 {@code null}。
     * <p>
     * 消费方 {@code AdminMessageHandler} 必须对 {@code null} 与"某个键为空"一视同仁地
     * <b>fail-closed</b>（禁用对应通道），不要在这里回退成默认凭据。
     */
    public EngineConfigYaml.AdminConfig getAdminConfig() {
        return engineConfig.getAdmin();
    }

    public String getHost() {
        return engineConfig.getHost();
    }

    public int getTCPSeverPort() {
        return engineConfig.getTcpServerPort();
    }

    /**
     * 优雅停服的宽限期（毫秒）；{@code 0} = 立即停服（与改造前一致）。
     * <p>
     * 大于 0 时：先停监听，再等已入队的请求排空（最多这么久），最后回滚命令链。
     * 负数视为配置错误（启动期失败）—— 静默按 0 处理会让"想等 5 秒"的笔误变成"立刻断"。
     *
     * @return 配置值（{@code >= 0}）
     * @throws IllegalStateException 配置为负数
     */
    public int getShutdownDrainTimeoutMS() {
        int configured = engineConfig.getShutdownDrainTimeoutMS();
        if (configured < 0) {
            throw new IllegalStateException("<EngineConfig> engine.yaml 的 shutdownDrainTimeoutMS=" + configured
                    + " 不能为负数：0 表示立即停服，正数才是宽限期毫秒数。");
        }
        return configured;
    }

    /**
     * 写进状态文件 {@code port.txt} 的端口（给外部监控/运维工具读）。
     * <p>
     * <b>为什么不是直接返回 {@code tcpServerPort}</b>（P0-7，2026-12-04）：配了
     * {@code transport.yaml} 的 {@code transportEngines} 之后，监听端口由每个端点自己决定，
     * {@code tcpServerPort} <b>不生效</b>。继续写它等于给运维一个「看起来对、其实没人监听」的端口。
     * 所以这里取<b>第一个端点</b>的端口；没配端点时才是 {@code tcpServerPort}（与改造前一致）。
     * <p>
     * <b>边界</b>：端点写 {@code 0}（OS 分配临时端口）时返回值就是 {@code 0} ——
     * 真实端口只有引擎启动后 {@code AbstractTransportEngine#getBoundPort()} 才知道，这里不猜。
     */
    public int statusPortForStatusFile() {
        List<EngineConfigYaml.TransportEngineConfigYaml> engines = getTransportEngines();
        if (!engines.isEmpty()) {
            Integer port = engines.get(0).getPort();
            if (port != null) {
                return port;
            }
        }
        return getTCPSeverPort();
    }

    public int getTCPInByteNumLimit() {
        return engineConfig.getTcpInByteNumLimit();
    }

    public int getTCPMaxConnLimitPerIP() {
        return engineConfig.getTcpMaxConnLimitPerIP();
    }

    public int getTCPTotalMaxConnLimit() {
        return engineConfig.getTcpTotalMaxConnLimit();
    }

    /**
     * Netty IO（worker）线程数。
     * <p>
     * <b>语义</b>：{@code 0} = 沿用 {@link com.zyd.game.engine.api.constants.ConfigConst#NIO_EVENT_LOOP_THREAD_NUM}
     * （保持改造前行为，升级不需要改配置）；正数 = 显式指定；<b>负数 = 启动期失败</b>
     * （静默按 0 处理会让「我想调成 N-1 个」这类笔误变成「还是旧的 4 个」，而且没有任何提示）。
     * <p>
     * <b>它只影响共享 event loop 组的首次创建</b>：组是进程级共享的，第二个引擎配不同值不会重建
     * （{@code TransportEventLoopGroups#acquire(int)} 会告警）。
     *
     * @return 配置值（{@code >= 0}）
     * @throws IllegalStateException 配置为负数
     */
    public int getIoWorkerThreads() {
        int configured = engineConfig.getIoWorkerThreads();
        if (configured < 0) {
            throw new IllegalStateException("<EngineConfig> engine.yaml 的 ioWorkerThreads=" + configured
                    + " 不能为负数：0 表示沿用 ConfigConst.NIO_EVENT_LOOP_THREAD_NUM，正数才是显式线程数。"
                    + "静默按 0 处理会让这个配置看起来生效了、实际还是旧值。");
        }
        return configured;
    }

    public int getSessionValidateTimeoutMS() {
        return engineConfig.getSession().getValidateTimeoutMS();
    }

    public int getSessionIdleStartTimeS() {
        return engineConfig.getSession().getIdleStartTimeS();
    }

    public int getSessionIdleEventPeriodMS() {
        return engineConfig.getSession().getIdleEventPeriodMS();
    }

    public int getSessionIdleKickoutTimeS() {
        return engineConfig.getSession().getIdleKickoutTimeS();
    }

    public String getWorkspaceConfigPath() {
        return workspaceConfigDir;
    }

    public boolean enableCmdPbResponseWithSeq() {
        return engineConfig.isEnableXtPBResponseWithSeq();
    }

    public boolean enablePrintOutput() {
        return engineConfig.getPrint().isOutput();
    }

    public boolean enablePrintPingPongOutput() {
        return engineConfig.getPrint().isPingPongOutput();
    }

    public IPListConfig getIpBlockListConfig() {
        return ipBlockListConfig;
    }

    public IPListConfig getIpWhiteListConfig() {
        return ipWhiteListConfig;
    }

    public boolean isInIPWhiteList(String ip) {
        return ipWhiteListConfig != null && ipWhiteListConfig.isInIPList(ip);
    }

    public boolean isInIPBlockList(String ip) {
        return ipBlockListConfig != null && ipBlockListConfig.isInIPList(ip);
    }

    // ========== 辅助方法 ==========
    /*
      这里过去有一个 getConfigValueByKey(String) + getStringFromEngineConfig 的"旧版 key 兼容层"：
      一个 switch，只认识少量字符串 key，其余一律返回 null。2026-10-13 删除，原因是它<b>本身就是缺陷源</b>：
      AdminAcccessibleIPRegex / AdminUser / AdminPassword / ProtoDescSetPath / ProtoMappingPath 五个键
      都不在那个 switch 里，于是"配了不生效"（前三个还让普通 admin 通道永远不可用）。
      判据：**配置的读取点必须是类型安全的 getter** —— 字符串 key 的 switch 漏一个 case 不会编译失败，
      也不会告警，只会静默返回 null。谁需要新配置就加字段 + getter（归属登记见 EngineConfigFile）。
    */
}