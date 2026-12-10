package com.zyd.game.gameserver.zone;

import java.util.OptionalInt;

import com.zyd.game.gameserver.config.AppConfig;

/**
 * <b>本进程的稳定节点 id</b>：{@code -Dcom.zyd.game.nodeId=<n>}（其次读 {@code msWorkspaceConfig.xml}
 * 的 {@code NodeId} 键）。
 *
 * <h2>为什么归属判断需要它</h2>
 * 旧口径是「本机 {@code Host:Port} 与库里 {@code ZoneConfig.HostPort4MainServer} 逐字比较」。
 * 这条口径有三个问题，且都不报错：
 * <ul>
 *   <li><b>改端口/改主机 = 全区服都不属于本机</b>：现象是服务在跑、日志干净、登录回 101；</li>
 *   <li><b>同一个合服单元可以被两行配到不同进程</b>：单元级数据（在线表、Redis 分片）各写一份，
 *       表现为「两边数据对不上」；</li>
 *   <li><b>地址是部署细节</b>：换机器就要改运营数据，而运营数据与部署拓扑本该分开。</li>
 * </ul>
 * 改成「归属由 {@code ZoneResource.NodeId} 决定」后，一个单元只可能属于一个节点 ——
 * 这是 schema 层面的约束，不靠运维自觉。
 *
 * <h2>为什么缺失就失败</h2>
 * 没有 nodeId 时无法回答「本机该跑哪些区服」。静默回落（跑全部 / 跑零个 / 猜一个）都会让
 * 「配错」变成「看起来正常的错数据」。所以这里直接抛，消息里指名是哪个键没配。
 *
 * <p><b>并发</b>：只读系统属性与应用配置快照，无状态。
 */
public final class NodeIdConfig {

    /** 启动参数名（推荐方式：{@code java -Dcom.zyd.game.nodeId=1 ...}）。 */
    public static final String PROPERTY = "com.zyd.game.nodeId";

    /** 工作区配置里的键（本地开发便利；生产用 {@link #PROPERTY}）。 */
    static final String APP_CONFIG_KEY = "NodeId";

    private NodeIdConfig() {
    }

    /** 已配置的节点 id；未配置返回空。 */
    public static OptionalInt configured() {
        String value = System.getProperty(PROPERTY);
        if (value == null || value.isBlank()) {
            value = appConfigValueOrNull();
        }
        if (value == null || value.isBlank()) {
            return OptionalInt.empty();
        }
        try {
            int nodeId = Integer.parseInt(value.trim());
            if (nodeId <= 0) {
                throw new IllegalStateException("<NodeIdConfig> 节点 id 必须为正：key=" + PROPERTY
                        + " value=" + value + "（0/负数不是合法节点）");
            }
            return OptionalInt.of(nodeId);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("<NodeIdConfig> 节点 id 不是数字：key=" + PROPERTY
                    + " value=" + value, e);
        }
    }

    /**
     * 工作区配置里的 {@code NodeId}；读不到（键不存在<b>或配置文件本身缺失</b>）返回 {@code null}。
     *
     * <p><b>为什么吞掉「配置文件缺失」</b>：{@link AppConfig} 在找不到 {@code msConfig.xml} /
     * {@code msWorkspaceConfig.xml} 时直接抛。那一步发生在引擎启动前，而本类被 {@code ZoneManager}
     * 构造期调用 —— 若把那个异常原样抛出去，报错会是「配置缺失：找不到 .../msConfig.xml」，
     * 与真正的原因（没配 nodeId）不是一回事。这里返回 {@code null}，由 {@link #requireNodeId()}
     * 给出带键名的说明；配置文件缺失本身仍会在引擎初始化时响亮失败。
     */
    private static String appConfigValueOrNull() {
        try {
            return AppConfig.get(APP_CONFIG_KEY);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 取节点 id；没配就抛。
     *
     * @throws IllegalStateException 未配置或不是正整数
     */
    public static int requireNodeId() {
        OptionalInt nodeId = configured();
        if (nodeId.isEmpty()) {
            throw new IllegalStateException("<NodeIdConfig> 缺少节点 id：请加启动参数 -D" + PROPERTY
                    + "=<节点 id>（或在 msWorkspaceConfig.xml 的 <KeyValueBatch> 里配 " + APP_CONFIG_KEY
                    + "）。归属由 ZoneResource.NodeId 决定，没有它无法判断本机该跑哪些区服 —— "
                    + "不猜、不回落（回落会把配错变成看起来正常的错数据）");
        }
        return nodeId.getAsInt();
    }
}
