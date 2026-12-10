package com.zyd.game.gameserver.db.runtime;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 逐行回调：{@code Db.executeQuery(sql, visitor)} 会对结果集每一行调一次。
 *
 * <p><b>定位</b>：与外部 {@code dbconnector} 的同名接口一一对应（方法名同为 {@code visitRow}，
 * 所以 2026-11-19 的 S4 切换只换了 import）。适合「只读、不构造对象」的扫描
 * （例如把整表读进一个 Map）。
 *
 * <p><b>边界</b>：回调里<b>不要</b>移动游标（{@code rs.next()} / {@code previous()}）——
 * 游标由调用方推进；移动了会跳行或死循环，而且不会有任何报错。
 */
@FunctionalInterface
public interface RowVisitor {

    void visitRow(ResultSet rs) throws SQLException;
}
