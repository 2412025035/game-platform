package com.zyd.game.rpc.peer.contract;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * <b>把「契约接口的一个本地实现」挂成互调操作表</b>：一个方法一个操作。
 *
 * <p><b>服务端为什么需要它</b>：{@code PeerCallServer} 只认「操作名 → 处理器」。
 * 契约接口说的是「方法 → 语义」，两者之间要有人做一次翻译：解请求 → 反射调方法 → 编返回值。
 * 这层翻译对每个契约都一样，所以放在框架里；<b>业务只写实现类</b>，不写分发代码。
 *
 * <p><b>校验在绑定时做完（缺 codec / 多 codec 都抛）</b>：少一个 codec 的表现是那个方法永远回
 * {@code FAILED}（或者更糟：`UNSUPPORTED`，看起来像没部署）；多一个 codec 通常是方法名拼错，
 * 而它对应的真实方法会静默走不到。两者都要在启动期报出来。
 *
 * <p><b>异常怎么传</b>：实现抛 {@link PeerCallRejectedException} 时原样透出（→ {@code REJECTED}，
 * 原因码回给调用方）；抛其它运行时异常时原样透出（{@code PeerCallServer} 折成 {@code FAILED}）；
 * 抛受检异常说明契约写错了（接口方法不该声明 checked），折成 {@link IllegalStateException}。
 *
 * <p><b>并发</b>：返回的操作表不可变；处理器无状态（转调实现），实现自身必须线程安全。
 */
public final class PeerBindings {

    private PeerBindings() {
    }

    /**
     * 绑定一个契约实现。
     *
     * @param contract       契约接口（必须标 {@link PeerContract}）
     * @param implementation 服务端的本地实现
     * @param codecs         方法名 → 编解码（必须与契约方法<b>完全一致</b>）
     * @return 操作名 → 互调处理器（可直接交给 {@code PeerCallServer}）
     * @throws IllegalArgumentException 契约不合法、codec 缺失或多出、实现类型不匹配
     */
    public static <T> Map<String, PeerCallHandler> bind(Class<T> contract, T implementation,
                                                        Map<String, PeerMethodCodec> codecs) {
        Objects.requireNonNull(implementation, "implementation");
        Objects.requireNonNull(codecs, "codecs");
        if (!contract.isInstance(implementation)) {
            throw new IllegalArgumentException("实现不是这个契约的实例：" + implementation.getClass().getName()
                    + " 未实现 " + contract.getName());
        }
        Map<String, Method> methods = PeerContracts.methodsOf(contract);
        PeerContracts.requireCodecs(contract, methods, codecs);

        Map<String, PeerCallHandler> handlers = new LinkedHashMap<>();
        for (Map.Entry<String, Method> entry : methods.entrySet()) {
            Method method = entry.getValue();
            PeerMethodCodec codec = codecs.get(entry.getKey());
            handlers.put(PeerContracts.operationOf(contract, method),
                    call -> PeerResult.of(codec.encodeReply(PeerInvocations.invoke(method, implementation,
                            codec.decodeRequest(call.payload())))));
        }
        return handlers;
    }
}
