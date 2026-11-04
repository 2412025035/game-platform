/**
 * 生命周期契约：{@code Command} 与 {@code LifecycleStage}。我把阶段顺序放在契约层，好让扩展与运行时读同一份。
 *
 * <p>
 * <b>为什么在契约层</b>：业务扩展基类 {@code api.extension.Extension} 继承 {@code Command}，
 * 所以"只想写一个扩展"的消费方也必须能读到它们。运行时的 {@code ListCommand} 按这里的
 * 阶段枚举顺序执行子命令、逆序回滚。
 *
 * <p>
 * <b>边界</b>：本包只有"阶段顺序 + 单次执行"的语义，不含任何具体组件；
 * 具体组件（配置、传输、处理器工厂……）都在 engine 运行时模块。
 */
package com.zyd.game.engine.api.core;