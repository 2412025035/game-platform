package com.zyd.game.misc.configparam.publish;

import java.util.List;
import java.util.Map;

import com.zyd.game.config.params.ParamEntry;

/**
 * <b>运营参数 base（{@code config_param}）的写入侧</b>：GM 的「读文件一键发布」用它。
 *
 * <h2>为什么 base 现在有两个写者</h2>
 * 原设计里 base 只由导出流程写（离线生成增量 SQL、人工执行），GM 只写覆盖。
 * 2026-12-09 用户定：线上救火不想再走「导出 → 生成 SQL → 人工执行 → 通知」四步，
 * 允许 GM <b>受控</b>发布 base —— 于是写入侧多了这条路。
 * 代价与约束写在这里，改之前先读：
 * <ul>
 * <li><b>仍是「一张表一个写者」的两条路径，而不是两个同时写</b>：导出流程与 GM 的写入都是
 * 单条 {@code INSERT ... ON DUPLICATE KEY UPDATE}，不会互相长时间持锁；</li>
 * <li><b>每批必须留下可追责的记录</b>：{@link #publish} 在<b>同一个事务</b>里写
 * {@code config_param_publish}（批次号、来源、摘要、行数、操作员、原因）。
 * 只写 values 不写记录 = 事后无法回答「这批是导出写的还是 GM 从哪个文件推的」；</li>
 * <li><b>只写变化行</b>：值没变的行不碰 {@code UpdatedAtMs} —— 否则每次发布都会改全表的
 * 时间戳，之后没人能从这张表看出「这次到底改了什么」。</li>
 * </ul>
 *
 * <h2>为什么读也在这一层</h2>
 * 「只写变化行」要求先读一次现状；把读放在同一个接口里，是为了让调用方拿到的
 * 快照与写入点一致（不跨接口各读一次，那样两次读之间可能夹着别人写入）。
 * 真正的原子性在 {@link #publish} 的事务里，本方法仅用于计算差量。
 *
 * <p><b>并发</b>：实现必须线程安全（GM 可能同时收到两个发布请求；批次号分配在事务内做）。
 */
public interface ConfigParamBaseWriter {

    /**
     * 差量比较用的键：{@code 表 + \u0000 + 键}。
     *
     * <p>用不可见分隔符而不是点号：表名与键名都允许点号，{@code a.b + c} 与 {@code a + b.c}
     * 拼出来一样，会漏判「新增 / 未变」。{@code \u0000} 不可能出现在这两个字段里
     * （{@code ParamEntry} 的形态校验只允许字母数字与 {@code _ . : -}）。
     *
     * <p>放在接口上是为了让「读」与「写」两侧用同一份拼法 —— 两边各拼一次，
     * 一旦其中一侧改了（例如换成另一个分隔符），差量计算就会把所有行都判成「新增」。
     *
     * @param table 配置表逻辑名
     * @param key   参数键
     * @return 差量比较用的键
     */
    static String baseKey(String table, String key) {
        return table + '\u0000' + key;
    }

    /**
     * 当前 base（{@code (表, 键) -> 值}），只用于计算差量。
     *
     * @param env 环境名
     * @return 该环境全部 base 行；一条都没有时返回空表（不是 {@code null}）
     */
    Map<String, String> currentBase(String env);

    /**
     * 写一批 base 变化行，并记一条发布记录。
     *
     * <p><b>批次号由实现分配</b>：取 {@code max(现在时刻, 该环境已有最大批次 + 1)}。
     * 不用「小整数自增」是因为导出流程的批次号由人工给（{@code --version}），
     * 两条路各发各的号必然撞；用毫秒量级的值既不会与导出的 1、2、3 相撞，也能按大小看出先后。
     *
     * @param env        环境名
     * @param rows       变化行（调用方已经去掉未变化行；空列表表示没有变化）
     * @param source     来源（上传文件名或 GM 主机路径），写进发布记录
     * @param digest     快照内容 sha256（64 位十六进制），写进发布记录
     * @param rowsParsed 解析出的总行数（用于回答「文件里有 200 行、只写了 3 行」）
     * @param operator   操作员（来自认证会话）
     * @param reason     为什么发布（可为空串）
     * @param nowMs      发布时刻（epoch 毫秒）
     * @return 本次批次号（写进 {@code config_param.Version} 与发布记录）
     * @throws IllegalArgumentException 参数非法（空环境名、空操作员、行对象为 null）
     */
    long publish(String env, List<ParamEntry> rows, String source, String digest,
                 int rowsParsed, String operator, String reason, long nowMs);
}
