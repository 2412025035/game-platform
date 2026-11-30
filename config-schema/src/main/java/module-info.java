/**
 * 配置表的<b>契约</b>：字段声明（{@link com.zyd.game.config.schema.FieldSpec}）、
 * 表 schema（{@link com.zyd.game.config.schema.SheetSchema}）、
 * 一条问题（{@link com.zyd.game.config.schema.ConfigProblem}）、
 * 类型文法（{@link com.zyd.game.config.schema.TypeText}）、
 * 表描述符（{@link com.zyd.game.config.schema.TableDescriptor} /
 * {@link com.zyd.game.config.schema.SheetDescriptor} /
 * {@link com.zyd.game.config.schema.DescriptorParser}）。
 *
 * <h2>为什么单独成一个模块</h2>
 * 同一份 schema 有两个使用者：写侧（导表工具，从 Excel 与描述符解析）与
 * 读侧（服务器启动时按 schema 校验产物）。契约只能有一份 ——
 * 两份必然漂移，而漂移的表现是「工具认为合法、服务器认为非法」，两边都觉得自己对。
 *
 * <p>放工具里会让服务器依赖工具（工具带 POI，15 MB）；放领域模块里会让工具
 * 背上 Hikari / Jedis。所以独立成一个「谁都可以依赖它，它不依赖谁」的底层模块，
 * 与 {@code base-util} 同一个定位。
 *
 * <h2>为什么只有 {@code java.xml} 一个 requires</h2>
 * 2026-11-26 起本模块承载<b>描述符解析</b>：写侧与读侧都要用同一份描述符，
 * 放这里才只有一份。它用 JDK 自带的 DOM / SAX，属于 {@code java.xml}，<b>不是第三方</b>：
 * 本模块仍然一个第三方构件都不引。
 *
 * <h2>不变量</h2>
 * <ul>
 *   <li>所有类型不可变（record + 不可变集合），可跨线程自由传递；</li>
 *   <li>{@link com.zyd.game.config.schema.FieldSpec} 只存<b>分解后</b>的语义值，
 *       类型文本由 {@link com.zyd.game.config.schema.TypeText} 双向转换 ——
 *       不存第二份文本，避免两者不一致；</li>
 *   <li>本模块只做「解析与校验」，<b>不做</b> I/O：读 Excel、写 JSONL 都在消费方。</li>
 * </ul>
 */
module com.zyd.game.config.schema {

    /** JDK 模块（不是第三方）：描述符解析用 DOM / SAX。 */
    requires java.xml;

    /** 唯一的对外包。几个类型互为参数，不值得再分 internal 子包。 */
    exports com.zyd.game.config.schema;
}
