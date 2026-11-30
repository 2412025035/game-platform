package com.zyd.game.misc.config.jsonl;

import com.google.gson.JsonObject;

/**
 * <b>一张表的读取契约</b>：产物名 + 把一行 JSON 变成对象。
 *
 * <p><b>为什么由调用方提供 {@code fromJson} 而不是反射</b>：反射需要运行期类型信息与字段名约定，
 * 而本工程的表模型是显式 record（{@code ItemDefine} 之类）。显式映射让「产物里多了个键」
 * 在编译期就看得见，而不是等到反射失败。
 *
 * <p><b>并发</b>：实现应无状态（加载时可能并行读多个表）。
 *
 * @param <T> 行类型
 */
public interface JsonlTable<T> {

    /** 产物名（{@code prop}）。必须与描述符里 {@code Sheet/@table} 一致。 */
    String tableName();

    /**
     * 主键（复合主键自行拼接）；返回 {@code null} = 这张表不按主键建索引。
     *
     * <p>由消费方声明而不是从描述符读：主键是「这张表怎么被查」的业务事实，
     * 而描述符里的 {@code key="true"} 是写侧用来校验 Excel 的声明 —— 两者通常一致，
     * 但读侧不该为了拿一个键名去依赖整份描述符。
     *
     * <p>非 {@code null} 时，读取器会检查重复：同一主键出现两次 = 启动失败
     * （否则「按 id 查」取到哪一条取决于读取顺序）。
     */
    default String keyOf(T row) {
        return null;
    }

    /**
     * 把一行 JSON 变成对象 —— <b>这里就是校验点</b>。
     *
     * <p>读的字段就是这张表业务需要的字段；缺了、类型不对、枚举映射不上，就在这一步抛。
     * 抛出的异常会被补上<b>行号</b>，并在遍历完所有行后一次报全（配置错误往往成批出现）。
     *
     * <p>不要以「反正上游校验过」为由假设某个键一定存在：上游（写侧）校验的是 Excel，
     * 而这里面对的是产物文件。只信自己读到的值，缺什么就报什么。
     *
     * <p>也不要校验业务不需要的东西（多出来的键、字段顺序、列数）—— 那属于配置管理，
     * 由写侧的 {@code manifest.jsonl}（sha256）负责发现，不该让服务起不来。
     *
     * @param row 一行 JSON（不可变，不要修改）
     * @return 行对象
     */
    T fromJson(JsonObject row);
}
