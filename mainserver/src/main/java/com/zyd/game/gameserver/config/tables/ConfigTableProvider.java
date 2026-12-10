package com.zyd.game.gameserver.config.tables;

import com.zyd.game.config.gen.Tables;

import java.util.List;

/**
 * <b>一个领域向通用装载器登记的「我有哪些表、怎么校验、怎么安装」</b>。
 *
 * <h2>为什么把三件事放在同一个接口里</h2>
 * 「本进程要哪些表」「这些表之间有什么规则」「校验通过后装到哪」是同一个领域的同一件事。
 * 拆成三个接口会让新增一个领域要改三处注册，而漏掉其中一处的后果是
 * <b>规则没跑</b>（配置有问题却启动成功）或 <b>表没装</b>（运行期查不到定义）。
 *
 * <h2>为什么要区分 validate 与 install</h2>
 * {@link ConfigTablesInitial} 先对所有领域跑 {@link #validate}，全部通过后才逐个 {@link #install}。
 * 这保证失败时进程内的配置状态是「一张都没装」—— 否则排查时看到的 catalog
 * 与产物内容对不上，会把人引向业务代码而不是配置本身。
 *
 * <p><b>并发</b>：只在启动链与关闭链调用，不并发。
 */
public interface ConfigTableProvider {

    /**
     * 本进程必须有的表（逻辑名，与产物清单里的 table 一致）。
     *
     * <p>缺失即启动失败。写成「必须列出」而不是「有就装」，是为了让
     * 「产物比代码旧」这种事故在启动期暴露，而不是等到某个玩法查不到定义。
     */
    List<String> requiredTables();

    /**
     * 业务规则校验（一次报全，不抛异常）。
     *
     * <p>类型与范围由导出侧的 schema 已经拦过一遍；这里只校验
     * <b>生成代码无法表达的业务约束</b>，例如「同一物品类型下多张表的 id 不能重叠」。
     *
     * @param tables 已通过清单校验的强类型表
     * @return 问题列表；空 = 通过
     */
    List<com.zyd.game.config.problem.ConfigProblem> validate(Tables tables);

    /**
     * 安装（只在 {@link #validate} 通过后调用）。
     *
     * @param tables 强类型表
     */
    void install(Tables tables);

    /**
     * 人读摘要（进启动日志与热更应答），例如 {@code currency 188 行、stuff 15 行}。
     *
     * <p>行数是「这次装的是哪一份」最直观的证据：只看快照哈希，运维无法判断
     * 「我推的这份是不是少了一张表」。默认空串，领域按需覆写。
     */
    default String summary(Tables tables) {
        return "";
    }

    /** 卸载（关闭链调用，幂等）。 */
    void clear();
}
