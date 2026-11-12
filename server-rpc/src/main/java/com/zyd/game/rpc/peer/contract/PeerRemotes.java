package com.zyd.game.rpc.peer.contract;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.rpc.peer.PeerCallClient;

/**
 * <b>生成契约的远端实现</b>：调用方拿到的对象实现了契约接口，每次调用都走一次互调。
 *
 * <p><b>为什么用动态代理而不是让人手写 stub</b>：手写 stub 的每个方法都要重复
 * 「拼操作名 → 编码 → 调 → 判状态 → 解码」五步。复制粘贴之间最容易漂移的正是<b>操作名</b>
 * （拼错一个字母 → 对端回 {@code UNSUPPORTED}，看起来像没部署）。代理只做一次这件事，
 * 而且操作名由 {@link PeerContracts} 从注解推导，改接口名不会静默改线格式。
 *
 * <p><b>什么时候该手写 stub</b>：需要额外行为时（重试、缓存、指标、降级）。那时用
 * {@link PeerCalls#call} 写一个显式的 {@code XxxRemote implements Xxx} 即可 —— 两条路共用同一套
 * 状态映射，不存在「代理能调、手写调不通」的分叉。
 *
 * <p><b>失败语义与手写 stub 一致</b>：业务拒绝 → {@code PeerCallRejectedException}（带原因码）；
 * 其它失败结论 → {@link PeerRemoteException}；传输故障 → {@code StatusRuntimeException}。
 *
 * <p><b>并发</b>：代理对象无状态（只持有客户端与 codec 表），可跨线程共享；
 * 返回的对象不是 {@code AutoCloseable} —— 通道由创建 {@link PeerCallClient} 的一方关闭。
 */
public final class PeerRemotes {

    private PeerRemotes() {
    }

    /**
     * 创建契约的远端实现。
     *
     * @param contract 契约接口（必须标 {@link PeerContract}）
     * @param client   已连接的客户端
     * @param codecs   方法名 → 编解码（必须与契约方法<b>完全一致</b>）
     * @return 实现了契约接口的对象
     * @throws IllegalArgumentException 契约不合法、codec 缺失或多出
     */
    public static <T> T remote(Class<T> contract, PeerCallClient client,
                               Map<String, PeerMethodCodec> codecs) {
        return remote(contract, client, codecs, Map.of());
    }

    /**
     * 创建契约的远端实现，并给每次调用带上<b>固定上下文</b>。
     *
     * <p><b>什么时候需要它</b>：对端按上下文做路由 / 校验时（例如跨服进程要 {@code purpose} /
     * {@code zone_id}）。约定是：<b>连接级、调用方级不变的元信息放 context；按调用变化的字段放方法参数</b>
     * （由 codec 编码进负载）。反过来把「发起服」塞进固定 context，会让同一个代理不能服务多个服。
     *
     * @param contract 契约接口（必须标 {@link PeerContract}）
     * @param client   已连接的客户端
     * @param codecs   方法名 → 编解码
     * @param context  每次调用都带上的上下文（{@code null} 视为空）
     * @return 实现了契约接口的对象
     */
    public static <T> T remote(Class<T> contract, PeerCallClient client,
                               Map<String, PeerMethodCodec> codecs, Map<String, String> context) {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(codecs, "codecs");
        Map<String, String> fixedContext = context == null ? Map.of() : Map.copyOf(context);
        Map<String, Method> methods = PeerContracts.methodsOf(contract);
        PeerContracts.requireCodecs(contract, methods, codecs);

        InvocationHandler handler = (proxy, method, arguments) -> {
            if (method.getDeclaringClass() == Object.class) {
                return objectMethod(proxy, method, arguments);
            }
            PeerMethodCodec codec = codecs.get(method.getName());
            byte[] payload = PeerCalls.call(client, PeerContracts.operationOf(contract, method), fixedContext,
                    codec.encodeRequest(arguments == null ? new Object[0] : arguments));
            if (method.getReturnType() == void.class) {
                return null;
            }
            return codec.decodeReply(payload);
        };
        return contract.cast(Proxy.newProxyInstance(contract.getClassLoader(),
                new Class<?>[] {contract}, handler));
    }

    /**
     * {@code toString} / {@code hashCode} / {@code equals} 不发网络请求。
     *
     * <p>理由：日志与集合会随手调它们 —— 让它们发一次 RPC，会在排障时把对端打挂，
     * 而且 {@code equals} 抛异常会让 {@code contains} 之类的调用变得不可预测。
     */
    private static Object objectMethod(Object proxy, Method method, Object[] arguments) {
        return switch (method.getName()) {
            case "toString" -> "Remote(" + proxy.getClass().getInterfaces()[0].getName() + ")";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == arguments[0];
            default -> throw new UnsupportedOperationException(method.getName());
        };
    }
}
