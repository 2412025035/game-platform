package com.zyd.game.jdbc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>按「目标库表」聚合后批量执行</b>：模块把行按目标分组交进来，它负责渲染与逐目标执行。
 *
 * <h2>它解决的是「谁来做路由」这件事</h2>
 * 刷库的公共设施（{@code misc.writebehind}）只管<b>什么时候刷</b>；<b>刷到哪个库哪张表</b>是模块的事。
 * 但「按目标聚合 → 渲染成一条多行语句 → 逐目标执行 → 失败时精确报告写到哪了」这段循环，
 * 每个模块都抄一遍就会各自跑偏（尤其是失败报告）。所以把它放在数据层做成一个共享执行器：
 * <ul>
 *   <li>模块<b>不</b>把 SQL 与库表交给 {@code misc.writebehind}（那会让公共层认识 JDBC 与路由规则）；</li>
 *   <li>模块只交「目标标识 + SQL 形状（头/行/尾）+ 每个目标的行参数」；</li>
 *   <li>目标标识是<b>不透明字符串</b>（例如 {@code "shard0.user_item"}），由模块自己的
 *       {@link JdbcResolver} 解释成 {@link Jdbc} —— 路由规则留在模块里。</li>
 * </ul>
 *
 * <h2>为什么目标标识必须是字符串而不是「库名 + 表名」</h2>
 * 路由规则不一定是「库名/表名」这么简单（可能是「按区服查库组 → 第 N 个连接池 → 表加后缀」）。
 * 用不透明标识 + 解析函数，公共层不需要理解任何路由语义；同一个标识必须稳定地解析到同一个连接，
 * 否则「同库同表合成一条语句」这个前提就不成立。
 *
 * <h2>失败语义</h2>
 * 逐目标执行（顺序 = 传入 Map 的顺序）。某目标失败时抛 {@link ShardedBatchException}，
 * 带上<b>已经写完的目标</b>：调用方据此只回滚没写成功的部分 —— 把已完成的也回滚会重复累加。
 *
 * <p><b>并发</b>：无可变状态，静态方法可并发调用。
 */
public final class ShardedBatchWriter {

    private ShardedBatchWriter() {
    }

    /**
     * <b>一个目标的执行器</b>：与 {@link Jdbc#update(String, Object...)} 同形。
     *
     * <p>用函数式接口而不是直接依赖 {@link Jdbc}：路由解析出来的可能是
     * {@code Jdbc}、事务内的 {@code Tx}、或测试替身 —— 只要「能执行一条带参数的 SQL」就够。
     */
    @FunctionalInterface
    public interface SqlExecutor {

        /**
         * @param sql  语句文本
         * @param args 按位置绑定的参数
         * @return 受影响行数
         */
        int update(String sql, Object... args);
    }

    /**
     * 把每个目标的行参数解析成执行器（路由规则在实现里）。
     *
     * <p><b>不要在这里建池</b>：连接池由组合根建，这里只按标识取一个已有的执行器。
     */
    @FunctionalInterface
    public interface JdbcResolver {

        /**
         * @param targetId 模块给的稳定标识
         * @return 该目标的执行器（不能为 null）
         */
        SqlExecutor resolve(String targetId);
    }

    /**
     * 逐目标执行：每个目标一条多行语句。
     *
     * @param resolver     目标标识 → {@link Jdbc}
     * @param head         语句头（到 {@code VALUES} 为止）
     * @param row          单行占位符
     * @param tail         语句尾（可为空串）
     * @param rowsByTarget 目标标识 → 该目标的行参数（顺序即语句里的行顺序）
     * @return 本次写掉的行数与语句数
     * @throws ShardedBatchException 某个目标失败（带已完成的目标）
     */
    public static Result write(JdbcResolver resolver, String head, String row, String tail,
                               Map<String, List<Object[]>> rowsByTarget) {
        if (resolver == null) {
            throw new IllegalArgumentException("resolver 不能为 null：没有它不知道该把行写到哪个库");
        }
        if (rowsByTarget == null || rowsByTarget.isEmpty()) {
            return new Result(0, 0);
        }
        List<String> completed = new ArrayList<>();
        int rowsWritten = 0;
        int statements = 0;
        for (Map.Entry<String, List<Object[]>> entry : rowsByTarget.entrySet()) {
            String targetId = entry.getKey();
            DeferredSql.Rendered rendered =
                    DeferredSql.render(head, row, tail, entry.getValue());
            if (!rendered.hasRows()) {
                completed.add(targetId);
                continue;
            }
            SqlExecutor executor = resolver.resolve(targetId);
            if (executor == null) {
                throw new IllegalArgumentException("目标「" + targetId + "」解析不到执行器："
                        + "路由表少了一项，或该分片的连接池没建");
            }
            try {
                executor.update(rendered.sql(), rendered.args());
            } catch (RuntimeException e) {
                throw new ShardedBatchException(completed, targetId, e);
            }
            completed.add(targetId);
            rowsWritten += rendered.rows();
            statements++;
        }
        return new Result(rowsWritten, statements);
    }

    /** 按目标分组的便捷构造（保持插入顺序）。 */
    public static Map<String, List<Object[]>> newTargets() {
        return new LinkedHashMap<>();
    }

    /**
     * 执行结果。
     *
     * @param rows       写掉的行数
     * @param statements 发出去的语句数（= 有行的目标数）
     */
    public record Result(int rows, int statements) {
    }

    /**
     * 某个目标执行失败。
     *
     * <p>两个信息的用途不同：{@link #completedTargets()} 是<b>已经写完</b>的目标
     * （调用方<b>不要</b>回滚这些，否则会把已提交的增量按"未写"重放过一次），
     * {@link #failedTarget()} 是失败的那个。把两者分开，调用方才有可能只重试“没写成”的部分。
     */
    public static class ShardedBatchException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final transient List<String> completedTargets;

        private final String failedTarget;

        /**
         * @param completedTargets 已经写完的目标
         * @param failedTarget     失败的目标
         * @param cause            底层异常
         */
        public ShardedBatchException(List<String> completedTargets, String failedTarget, RuntimeException cause) {
            super("批量写库在目标「" + failedTarget + "」失败（已完成 " + completedTargets.size()
                    + " 个目标）：" + (cause == null ? "未知原因" : cause.getMessage()), cause);
            this.completedTargets = List.copyOf(completedTargets);
            this.failedTarget = failedTarget;
        }

        /** 已经写完的目标。 */
        public List<String> completedTargets() {
            return completedTargets;
        }

        /** 失败的目标。 */
        public String failedTarget() {
            return failedTarget;
        }
    }
}
