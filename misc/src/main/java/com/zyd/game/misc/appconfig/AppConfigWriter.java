package com.zyd.game.misc.appconfig;

import java.util.List;

/**
 * <b>通用配置的写入契约</b>：只给 GM 的组合根引用。
 *
 * <h2>三条不变量（每条都由实现用事务保证）</h2>
 * <ul>
 * <li><b>写值就 bump 版本</b>：{@code app_config_version.Version = Version + 1} 与写值在
 *     <b>同一个事务</b>里。分开做会出现「值换了、版本没变」——那么所有按版本轮询的进程
 *     都<b>永远不会</b>看到这次改动，而库里看着是对的。</li>
 * <li><b>每次变更都留记录</b>：{@link #put} 与 {@link #publish} 都往 {@code app_config_publish}
 *     写一行（单键改的 {@code Source} 是 {@code gm:single}）。没有记录时，「这个值是谁改的、
 *     什么时候改的」只能靠猜；行上的 {@code UpdatedBy} 只保留<b>最后一次</b>。</li>
 * <li><b>值按 {@code ValueType} 规范化</b>：{@code DEBUG=tru} 被 {@code parseBoolean} 静默变 false，
 *     所以写入前必须 {@link AppConfigEntry.ValueType#normalize(String)}，非法值直接拒。</li>
 * </ul>
 *
 * <h2>删除的语义</h2>
 * {@link #delete} 删掉那一行 = 这个键<b>不存在</b>了，读它的代码走「没配 → 默认值」分支。
 * 这正是「撤销」该有的样子（上一个设计的 {@code IsActive=0} 是同一件事的另一种写法，
 * 但多了一列状态、多一条判据）。
 *
 * <h2>整批替换</h2>
 * {@link #publish} 是「这份文件就是现在的全部配置」：写变化行 + 删掉文件里没有的键，同一事务。
 * 只传某一类 Scope 的文件时用 {@code prune=false}，否则会删掉另一类的键。
 *
 * <p><b>并发</b>：实现必须线程安全。两次并发写会在版本行与数据行的锁上串行化，
 * 结果是「后提交的那批生效」，且两次的版本号必然不同（版本行是同一个热点）。
 */
public interface AppConfigWriter {

    /**
     * 写一条配置（不存在则插入，存在则更新），并 bump 版本 + 记一条变更记录。
     *
     * @param env      环境
     * @param scope    作用域（决定生效方式）
     * @param group    命名空间（{@code null} 按空串）
     * @param key      键
     * @param value    值（按 {@code type} 校验并规范化）
     * @param type     值类型
     * @param restartRequired 改了是否必须重启才生效（ENV 类常见；BIZ 一般为 false）
     * @param operator 操作员（来自认证会话）
     * @param reason   为什么改（可空）
     * @return 写入后的这一行
     * @throws IllegalArgumentException 参数非法，或值不符合 {@code type}
     */
    AppConfigEntry put(String env, AppConfigEntry.Scope scope, String group, String key,
                       String value, AppConfigEntry.ValueType type, boolean restartRequired,
                       String operator, String reason);

    /**
     * 删掉一条配置（= 该键不存在了），并 bump 版本 + 记一条变更记录。
     *
     * @param env      环境
     * @param scope    作用域
     * @param group    命名空间（{@code null} 按空串）
     * @param key      键
     * @param operator 操作员
     * @param reason   为什么删（可空）
     * @return 是否真的删掉了一行（{@code false} = 本来就没有这个键，调用方应告诉使用者「没改到」）
     */
    boolean delete(String env, AppConfigEntry.Scope scope, String group, String key,
                   String operator, String reason);

    /**
     * 整批替换（一份文件 = 现在的全部配置）。
     *
     * @param env      环境
     * @param rows     变化行（已按值去重；空列表表示没有值变化）
     * @param deleteKeys 要从库里删掉的键（文件里没有的旧键；{@code prune=false} 时给空列表）
     * @param source   来源（上传文件名 / GM 主机路径），进变更记录
     * @param digest   内容 sha256，进变更记录
     * @param rowsParsed 解析出的总行数（回答「文件里 200 行、只写了 3 行」）
     * @param operator 操作员
     * @param reason   为什么发布（可空）
     * @param nowMs    发布时刻
     * @return 批次号（写进 {@code app_config.Version} 与新版本行的值）
     */
    long publish(String env, List<AppConfigEntry> rows, List<Key> deleteKeys,
                 String source, String digest, int rowsParsed, String operator, String reason,
                 long nowMs);

    /**
     * 一个键的身份（删除时只需要它，不需要值与类型）。
     *
     * @param scope 作用域
     * @param group 命名空间（{@code null} 按空串）
     * @param key   键
     */
    record Key(AppConfigEntry.Scope scope, String group, String key) {

        public Key {
            if (scope == null) {
                throw new IllegalArgumentException("要删除的键缺 Scope");
            }
            group = group == null ? "" : group;
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("要删除的键缺 AppKey：" + scope + "/" + group);
            }
        }

        /** 供日志与报告用的标识。 */
        public String id() {
            return scope + "/" + (group.isEmpty() ? "" : group + ".") + key;
        }
    }
}
