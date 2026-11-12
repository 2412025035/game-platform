package com.zyd.game.rpc.crossserver;

import java.util.Map;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

/**
 * <b>跨服的路由规则（可插拔）</b>：把一次互调请求解析成「该由哪个分片处理」。
 *
 * <p><b>为什么抽成接口</b>：跨服调用的<b>模式</b>是「按规则把请求送到某个分片处理」，
 * 而规则本身不止一种 —— 现在最常用的是<b>按战区</b>（{@link WarZoneCrossServerRouter}），
 * 将来可能按渠道、按战场、按自定义键。把规则写死在服务里，每加一种就要改协议与分发代码；
 * 抽出来之后，换规则只是换一个实现。
 *
 * <p><b>拒绝要用 {@link PeerCallRejectedException}</b>：它带机器可读的原因码
 * （例如 {@code VERSION_MISMATCH} / {@code NO_ROUTE}），调用方据此决定动作 ——
 * 返回 null 或空串会把「没路由」与「路由到 0 号」混在一起。
 *
 * <p><b>并发</b>：实现必须线程安全（不同会话的调用并行进来）。
 */
public interface CrossServerRouter {

    /**
     * 解析路由。
     *
     * @param call 原始请求（操作名 / 上下文 / 负载）
     * @return 路由结果
     * @throws PeerCallRejectedException 拒绝（缺上下文 / 版本不符 / 无归属），原因码原样回给调用方
     */
    Route route(PeerCall call);

    /**
     * 路由结果。
     *
     * @param shardId    路由到的分片号（战区规则里是战区组号；别的规则里是别的分组号）
     * @param context    回填给调用方的元信息（例如 {@code snapshot_version} / {@code group_index} /
     *                   {@code period_key}），会原样出现在响应的 context 里
     * @param attachment 路由实现附加的领域对象（战区规则里是 {@code WarZoneRef}）。
     *                   处理器知道自己是哪个领域，按需强转；路由实现必须保证同一规则下类型一致
     */
    record Route(int shardId, Map<String, String> context, Object attachment) {

        public Route {
            context = context == null ? Map.of() : Map.copyOf(context);
        }
    }
}
