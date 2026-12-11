/**
 * 内容表（策划配置）的生成代码与只读装载。
 *
 * <h2>在模块图中的位置</h2>
 * <pre>
 *   mainserver ──→ config-tables ──→ gson
 * </pre>
 * 本模块<b>不认识</b> engine / actor / misc / data，也不依赖任何存储或通信构件。
 * 它是「配置产物」的形状：强类型表 + 清单校验 + 不可变快照。
 *
 * <h2>为什么配置装载要独立成模块</h2>
 * 文件型配置不依赖数据库、Redis 与调度器，必须在启动链的最前面就能跑；
 * 把它塞进 misc（连带 Hikari / Jedis / slf4j）会让「配置本身有问题」的失败被推迟到连库之后。
 *
 * <h2>gen 与 luban 包不许手改</h2>
 * {@code com.zyd.game.config.gen} 与 {@code luban} 由导表工具按模板生成，
 * 手改会在下次导出时被覆盖。需要改行为，改模板（{@code game-platform/export/luban/Templates}）后重新导出。
 *
 * <h2>还有 {@code params}：运营参数快照格式</h2>
 * {@code com.zyd.game.config.params} 是 B 层（运营参数）的 {@code params.jsonl} 解析与判重。
 * 它与内容表产物共用本模块，是因为导表工具与 GM 都要用同一份规则，而 GM 不能依赖离线工具
 * （会把 POI 拖进管理端）；本模块只依赖 gson，两边都能引。
 *
 * <p><b>并发</b>：生成表的行对象是不可变的；表容器只读（{@code Collections.unmodifiable*}）。
 */
module com.zyd.game.config.tables {

    /** 生成代码用 Gson 解析 JSON（模块名是 com.google.gson，不是按文件名推导的 gson）。 */
    requires com.google.gson;

    /** 表入口（各表 getter）与表容器。 */
    exports com.zyd.game.config.gen;

    /** 具体表的行类型（例如 Currency / Stuff）与表容器。 */
    exports com.zyd.game.config.gen.item;

    /** 手写运行时：清单校验、装载、快照、发布。 */
    exports com.zyd.game.config.runtime;

    /** 一条配置问题（导出期与装载期共用同一形状）。 */
    exports com.zyd.game.config.problem;

    /** 运营参数快照（{@code params.jsonl}）的解析与判重：导表工具与 GM 共用同一份规则。 */
    exports com.zyd.game.config.params;
}
