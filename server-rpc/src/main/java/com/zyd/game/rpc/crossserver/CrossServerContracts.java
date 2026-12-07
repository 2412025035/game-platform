package com.zyd.game.rpc.crossserver;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerInvocations;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * <b>把「契约接口的实现」接进跨服进程</b>：一个方法一个操作，先路由再执行。
 *
 * <p><b>为什么需要它</b>：跨服是业务处理器的主战场，而 {@link CrossServerRouting#wrap} 要的是
 * 字节层的 {@link CrossServerHandler}（输入里带已算好的 {@link CrossServerRouter.Route}）。
 * 没有这一层，业务就得为每个操作写「解负载 → 调方法 → 编返回值」，与
 * {@code com.zyd.game.rpc.peer.contract} 的定位（接口即协议）矛盾。
 *
 * <p><b>操作名与调用方一致</b>：名字由 {@code @PeerContract} 的前缀 + 方法名生成，与
 * {@code PeerBindings} / {@code PeerRemotes} 同一套规则 —— 所以调用方可以原样用
 * {@code PeerRemotes.remote(契约, 客户端, codecs)}，不需要知道对端是跨服进程还是别的进程。
 *
 * <p><b>路由结果为什么不传给实现</b>：{@link CrossServerRouter.Route} 决定的是<b>这次调用由哪个分片实例处理</b>，
 * 不是「业务要做什么」—— 业务需要的输入（例如 zoneId）本来就由调用方放在参数里。
 * 只有诊断类操作（要把 group / period 回显出来）才需要 route，那类操作继续用字节层的
 * {@link CrossServerHandler}（它能读到 {@code call.route()}），不要为了它们把 Route 写入契约 ——
 * 那会让同一个接口在调用方那边多出一个自己填不了、只能传 {@code null} 的参数。
 *
 * <p><b>失败语义与直接实现 {@link CrossServerHandler} 完全一致</b>：实现抛
 * {@code PeerCallRejectedException} → {@code REJECTED}（原因码原样带回）；其它异常 → {@code FAILED}。
 *
 * <p><b>并发</b>：返回的操作表不可变；处理器无状态，实现类必须线程安全。
 */
public final class CrossServerContracts {

    private CrossServerContracts() {
    }

    /**
     * 适配一个契约实现。
     *
     * @param contract       契约接口（必须标 {@code @PeerContract}）
     * @param implementation 本地实现
     * @param codecs         方法名 → 编解码（必须与契约方法完全一致）
     * @return 操作名 → 跨服业务处理器（交给 {@link CrossServerRouting#wrap}）
     * @throws IllegalArgumentException 契约不合法、codec 缺失或多出、实现类型不匹配
     */
    public static <T> Map<String, CrossServerHandler> adapt(Class<T> contract, T implementation,
                                                            Map<String, PeerMethodCodec> codecs) {
        Objects.requireNonNull(implementation, "implementation");
        Objects.requireNonNull(codecs, "codecs");
        if (!contract.isInstance(implementation)) {
            throw new IllegalArgumentException("实现不是这个契约的实例：" + implementation.getClass().getName()
                    + " 未实现 " + contract.getName());
        }
        Map<String, Method> methods = PeerContracts.methodsOf(contract);
        PeerContracts.requireCodecs(contract, methods, codecs);

        Map<String, CrossServerHandler> handlers = new LinkedHashMap<>();
        for (Map.Entry<String, Method> entry : methods.entrySet()) {
            Method method = entry.getValue();
            PeerMethodCodec codec = codecs.get(entry.getKey());
            handlers.put(PeerContracts.operationOf(contract, method), call -> codec.encodeReply(
                    PeerInvocations.invoke(method, implementation, codec.decodeRequest(call.payload()))));
        }
        return handlers;
    }
}
