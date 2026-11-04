/**
 * Actor 运行时（底层架构包，谁都可以依赖它、它不依赖任何自有模块）。
 *
 * <h2>我为什么只导出一个包</h2>
 * 我把 50 个类分成两处：对外 API 在 {@code com.zyd.game.actor}，实现都在
 * {@code com.zyd.game.actor.internal}。后者<b>刻意不导出</b> ——
 * 那里的类型必须是 {@code public}（跨包使用需要），但模块外读不到，
 * 于是"内部实现"与"对外 API"之间有了<b>机制</b>上的边界，而不只是文档约定。
 *
 * <h2>我为此付的代价（拆分时量过，2026-10-10）</h2>
 * 跨包访问只能靠 {@code public}：内部包里的成员全部放宽成 {@code public}
 * （数量见 {@code platform/actor-virtual/copilot-instructions.md}），
 * 另有 {@code ActorRuntimeConfig}（含其嵌套类型 {@code RuntimeProfileConfig}）与
 * {@code ManagedActor} 的若干成员从"包内可见 / protected"变成 {@code public}。
 * 换句话说：JPMS 用"模块间封装"换掉了"模块内包级封装"。
 *
 * @see com.zyd.game.actor
 */
module com.zyd.game.actor {

        /** 日志。我让 {@code ActorLog} 只依赖 SLF4J 门面：底层包不该绑定某个日志实现。 */
    requires transitive org.slf4j;

        /** {@code actor_runtime.xml} 的解析。我用 JDK 自带 DOM，不引第三方解析器 —— 底层包多一个依赖就多一份传递负担。 */
    requires java.xml;

        /** 唯一的对外包。我只导出它，{@code internal} 刻意不导出。 */
    exports com.zyd.game.actor;
}