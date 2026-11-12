package com.zyd.game.rpc.peer.contract;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import com.zyd.game.rpc.peer.PeerCallRejectedException;

/**
 * <b>调用契约实现并保持失败语义</b>：反射调用的异常必须按「拒绝 / 运行时失败 / 契约写错」分开。
 *
 * <p><b>为什么单独成类</b>：服务端有两个适配层（普通互调 {@link PeerBindings}、跨服
 * {@code CrossServerContracts}），两边都要做同一件事。各写一份的结果是其中一处把
 * {@link PeerCallRejectedException} 包进 {@code IllegalStateException}，于是「业务拒绝」变成
 * 「处理器失败」—— 调用方从「改配置 / 不重试」变成「告警 / 重试」。
 *
 * <p><b>为什么受检异常折成 {@link IllegalStateException}</b>：接口方法不该声明 checked
 * （契约是两侧共享的，checked 异常会把实现细节泄进协议）。真的声明了说明契约写错了，
 * 消息里带方法名，能在启动 / 首次调用时立刻定位。
 *
 * <p><b>并发</b>：无状态。
 */
public final class PeerInvocations {

    private PeerInvocations() {
    }

    /**
     * 调用一个契约方法。
     *
     * @param method         契约接口里声明的方法
     * @param implementation 本地实现
     * @param arguments      参数（顺序与形参一致，基础类型用装箱值）
     * @return 返回值（{@code void} 方法为 {@code null}）
     * @throws PeerCallRejectedException 实现主动拒绝（原样透出，最终变成 {@code REJECTED}）
     * @throws RuntimeException          实现抛的运行时异常（原样透出，最终折成 {@code FAILED}）
     */
    public static Object invoke(Method method, Object implementation, Object[] arguments) {
        try {
            return method.invoke(implementation, arguments);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof PeerCallRejectedException rejected) {
                throw rejected;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("契约方法抛了受检异常（接口不该声明 checked）："
                    + method.getDeclaringClass().getName() + "#" + method.getName(), cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("契约方法不可访问（实现类与接口的可见性不一致？）："
                    + method.getDeclaringClass().getName() + "#" + method.getName(), e);
        } catch (IllegalArgumentException e) {
            // 参数个数/类型与 codec 解出来的不匹配：是 codec 写错了，不是对端的问题。
            throw new IllegalStateException("codec 解出的参数与方法签名不匹配："
                    + method.getDeclaringClass().getName() + "#" + method.getName(), e);
        }
    }
}
