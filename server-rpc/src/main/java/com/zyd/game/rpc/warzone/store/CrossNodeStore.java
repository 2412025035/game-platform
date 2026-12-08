package com.zyd.game.rpc.warzone.store;

import java.util.Optional;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.NodeDirectory;

/**
 * 跨服节点注册表的存储端口（只有控制面与跨服宿主用到）。
 *
 * <p><b>为什么单独一个端口</b>：承载计算与故障接管都要读节点目录，但只有注册/心跳写它；
 * 把读写塞进同一个接口会让「只想读目录」的路由侧也拿到写能力。
 */
public interface CrossNodeStore {

    /** 全部节点（按 nodeId 升序）。 */
    NodeDirectory directory();

    /** 单个节点；未注册返回空。 */
    Optional<CrossNodeInfo> node(String nodeId);

    /**
     * 注册或续心跳。
     *
     * <p><b>代次只能前进</b>：请求代次小于库里当前值时，库里的值保留（返回库里的值）——
     * 否则一个已重启过两次的节点用旧进程发来的心跳就能把代次退回去，
     * 让「识别上一代通道」失效。
     *
     * @return 服务端确认的节点信息（代次可能比请求的大）
     */
    CrossNodeInfo registerOrHeartbeat(CrossNodeInfo node, long nowMs);
}
