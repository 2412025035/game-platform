/**
 * 最底层的通用工具（字符串、摘要、前置校验、结构化日志的形状）：<b>零第三方依赖</b>，只用 JDK。
 *
 * <h2>在模块图中的位置</h2>
 * <pre>
 *   base-util  ←  actor-*  ←  engine-api  ←  engine  ←  engine-demo / 业务服
 *   （本模块，最底）                                  ←  windowbench
 * </pre>
 * 与 actor 同一个定位：谁都可以依赖它，它不依赖任何自有模块，也不依赖任何第三方。
 * 依赖方向是单向的，本模块<b>不认识</b>上面任何一个模块。
 *
 * <h2>为什么这里没有 requires</h2>
 * 一个 {@code requires} 都没有，意味着本模块只用 {@code java.base}。
 * 这是有意保留的空位：任何人想往这里加依赖，都会先在模块描述符上看到「这里原本是空的」，
 * 而不是在 pom 里悄悄多出一行 —— 那行会被所有上层模块继承。
 *
 * @see com.zyd.game.base.util
 */
module com.zyd.game.base.util {

    /** 唯一的对外包。几个工具类不值得再分 internal 子包。 */
    exports com.zyd.game.base.util;
}
