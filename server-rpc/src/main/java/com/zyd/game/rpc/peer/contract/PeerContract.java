package com.zyd.game.rpc.peer.contract;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <b>把一个 Java 接口声明成远程契约</b>：接口方法名 = 操作名的一部分，接口本身就是协议。
 *
 * <p><b>为什么要有前缀（{@link #value()}）而不是直接用方法名</b>：方法名只在接口内唯一，
 * 而操作名是<b>整个进程</b>的键（{@code PeerCallServer} 按它分发）。两个模块各有一个
 * {@code query} 方法时，没有前缀就会互相覆盖 —— 而覆盖是静默的（谁登记得晚谁生效）。
 * 前缀还让线上看到的名字不随接口重命名而漂移：改接口名不该改线格式。
 *
 * <p><b>为什么是注解而不是约定</b>：前缀进线格式。写死在代码里，改它必须过一次评审、
 * 并同步改对端；靠「包名推导」之类的约定，重构（搬包、改模块名）会静默改协议。
 *
 * <p><b>用法</b>：接口标 {@code @PeerContract("warzone")}，方法 {@code getSnapshot} 的操作名就是
 * {@code warzone.getSnapshot}。契约的<b>两侧实现是分开的</b>：
 * <ul>
 *   <li>服务端：业务实现这个接口，用 {@link PeerBindings#bind} 把方法表交给 {@code PeerCallServer}；</li>
 *   <li>调用方：<b>另写一个实现类</b>（远端 stub），用 {@link PeerCalls#call} 发请求、把负载交给
 *       {@link PeerMethodCodec} 解回来 —— 不把网络逻辑塞进业务类。</li>
 * </ul>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface PeerContract {

    /** 操作名前缀；最终操作名 = {@code value + "." + 方法名}。 */
    String value();
}
