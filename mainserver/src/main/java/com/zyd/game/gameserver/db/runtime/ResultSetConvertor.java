package com.zyd.game.gameserver.db.runtime;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;

/**
 * 把<b>当前行</b>转成一个对象。
 *
 * <p><b>定位</b>：与外部 {@code dbconnector.ResultSetConvertor} 一一对应 —— 2026-11-19 的 S4
 * 切换就是「换 import + 删 pom 依赖」，业务代码一行没改。外部实现的两个
 * {@code ResultSetHandler} 字段是包私有的、只给外部 {@code Db} 用；
 * 本工程的 {@link JdbcDb} 自己推进游标，所以这里<b>只有</b> {@code convert} 一个抽象方法，
 * 外加几个常用的静态实例（{@code STRING} / {@code OBJECT} / {@code INTEGER} / {@code LONG} /
 * {@code SHORT} / {@code OBJECT_ARRAY}，与外部同名同语义）。
 *
 * <p><b>边界</b>：{@code convert} 里<b>不要</b>移动游标（{@code next()} / {@code previous()}）——
 * 游标由 {@link JdbcDb} 推进；移动了会跳行。
 *
 * <p><b>并发</b>：无状态（子类自己保证）；静态实例不可变，可共享。
 */
public abstract class ResultSetConvertor<T> {

    public static final ResultSetConvertor<String> STRING = new ResultSetConvertor<String>() {
        @Override
        public String convert(ResultSet rs) throws SQLException {
            return rs.getString(1);
        }
    };

    public static final ResultSetConvertor<Object> OBJECT = new ResultSetConvertor<Object>() {
        @Override
        public Object convert(ResultSet rs) throws SQLException {
            return rs.getObject(1);
        }
    };

    public static final ResultSetConvertor<Integer> INTEGER = new ResultSetConvertor<Integer>() {
        @Override
        public Integer convert(ResultSet rs) throws SQLException {
            return rs.getInt(1);
        }
    };

    public static final ResultSetConvertor<Long> LONG = new ResultSetConvertor<Long>() {
        @Override
        public Long convert(ResultSet rs) throws SQLException {
            return rs.getLong(1);
        }
    };

    public static final ResultSetConvertor<Short> SHORT = new ResultSetConvertor<Short>() {
        @Override
        public Short convert(ResultSet rs) throws SQLException {
            return rs.getShort(1);
        }
    };

    public static final ResultSetConvertor<Object[]> OBJECT_ARRAY = new ResultSetConvertor<Object[]>() {
        @Override
        public Object[] convert(ResultSet rs) throws SQLException {
            int columnCount = rs.getMetaData().getColumnCount();
            Object[] resultArray = new Object[columnCount];
            for (int i = 1; i <= columnCount; i++) {
                resultArray[i - 1] = rs.getObject(i);
            }
            return resultArray;
        }
    };

    /**
     * 把当前行转成对象；<b>不要移动游标</b>。
     *
     * @param rs 已定位在当前行的结果集
     */
    public abstract T convert(ResultSet rs) throws SQLException;

    /** 供 {@link JdbcDb} 复用的列表类型：外部实现的返回值就是 {@code ArrayList}。 */
    static <T> ArrayList<T> newList() {
        return new ArrayList<T>();
    }
}
