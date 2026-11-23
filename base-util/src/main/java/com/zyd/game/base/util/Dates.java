package com.zyd.game.base.util;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;

/**
 * 日期格式化/解析的<b>唯一出处</b>：模式串与「按天取整」的口径都集中在这里。
 *
 * <p><b>为什么不用 {@code java.time}</b>：本工程的既有数据（日志时间、配置里的
 * {@code yyyy-MM-dd HH:mm:ss}）与 {@code java.util.Date} 绑在一起，调用点遍布 DAO 与日志写手。
 * 全量改成 {@code LocalDateTime} 是另一件事（要连表结构与线上格式一起动），不在退出外部构件的范围内。
 *
 * <p><b>线程安全</b>：{@link SimpleDateFormat} 不是线程安全的，所以每个模式各自 {@link ThreadLocal} 一份
 * —— 与替换前的实现同一做法。**不要**把这些 formatter 提成静态字段直接共享。
 *
 * <p><b>解析口径</b>：{@code parse} 系列沿用旧实现 —— 解析失败返回 {@code null}（不抛），
 * 且年份不在 1000–9999 时也返回 {@code null}（挡住 {@code "0000-00-00"} 这类脏数据）。
 */
public final class Dates {

    public static final String PATTERN_YMD = "yyyy-MM-dd";

    public static final String PATTERN_YMD_HMS = "yyyy-MM-dd HH:mm:ss";

    private static final ThreadLocal<SimpleDateFormat> YMD =
            ThreadLocal.withInitial(() -> new SimpleDateFormat(PATTERN_YMD));

    private static final ThreadLocal<SimpleDateFormat> YMD_HMS =
            ThreadLocal.withInitial(() -> new SimpleDateFormat(PATTERN_YMD_HMS));

    private Dates() {
    }

    /** 当天 00:00:00.000（本地时区）。 */
    public static Date todayDate() {
        return toDate(System.currentTimeMillis());
    }

    /** 把毫秒时间戳按<b>天</b>取整（本地时区 00:00:00.000）。 */
    public static Date toDate(long epochMillis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(epochMillis);
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar.getTime();
    }

    /** 格式化为 {@code yyyy-MM-dd}。 */
    public static String formatYMD(Date date) {
        return YMD.get().format(date);
    }

    /** 格式化为 {@code yyyy-MM-dd HH:mm:ss}。 */
    public static String formatYMDHMS(Date date) {
        return YMD_HMS.get().format(date);
    }

    /** 解析 {@code yyyy-MM-dd}；失败返回 {@code null}。 */
    public static Date parseYMD(String text) {
        return parse(YMD.get(), text);
    }

    /** 解析 {@code yyyy-MM-dd HH:mm:ss}；失败返回 {@code null}。 */
    public static Date parseYMDHMS(String text) {
        return parse(YMD_HMS.get(), text);
    }

    /**
     * 解析并做年份合理性检查：失败或年份不在 1000–9999 时返回 {@code null}。
     *
     * <p>沿用旧实现的 {@code SimpleDateFormat.parse}（宽松模式）：{@code "2026-02-31"} 会被
     * 滚到 3 月而不是报错。需要严格解析时在这里加 {@code setLenient(false)}，
     * 但那会改变既有配置的解析结果，属单独决定。
     */
    private static Date parse(SimpleDateFormat format, String text) {
        try {
            Date date = format.parse(text);
            Calendar calendar = Calendar.getInstance();
            calendar.setTime(date);
            int year = calendar.get(Calendar.YEAR);
            return year >= 1000 && year <= 9999 ? date : null;
        } catch (Exception e) {
            return null;
        }
    }
}
