package com.zyd.game.gameserver.user.idcard;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.Date;

/**
 * <b>身份证号的两件事</b>：格式是否合法、是否已满 18 岁。全是静态纯函数，无状态。
 *
 * <h2>支持哪两种号码</h2>
 * <ul>
 *   <li><b>18 位</b>：6 位地址码 + 8 位出生日期（{@code yyyyMMdd}）+ 3 位顺序码 + 1 位校验码。
 *       校验码按 GB11643-1999 加权求和取模（权 {@code 7 9 10 5 8 4 2 1 6 3 7 9 10 5 8 4 2}，
 *       余数 {@code 0..10} 依次对应 {@code 1 0 X 9 8 7 6 5 4 3 2}）；</li>
 *   <li><b>15 位</b>：老号码，无校验位，只校验地址码与出生日期（{@code yyMMdd}）。</li>
 * </ul>
 *
 * <h2>三个必须知道的行为</h2>
 * <ul>
 *   <li><b>非法号码不会抛异常</b>，一律返回 {@code false} / {@link Long#MAX_VALUE}：
 *       这些方法被登录与防沉迷链路调用，抛异常会把「用户填错」变成「服务端错误」；</li>
 *   <li><b>{@link #isAdult(Date, String)} 用毫秒比较</b>而不是「年龄 &ge; 18」：
 *       生日当天满 18 岁必须立刻算成年，按年差算会把当天的用户误判成未成年；</li>
 *   <li><b>地址码白名单是显式表</b>（见 {@link #CITY_CODES}）。新增行政区划要改这里 ——
 *       漏改的表现是「新号段一律判非法」，而不是报错。</li>
 * </ul>
 *
 * <p><b>并发</b>：无可变状态，任意线程可调用。
 */
public final class IdCardUtil {

    /**
     * 省 / 直辖市 / 特别行政区代码白名单。
     *
     * <p>为什么是白名单而不是「前两位是数字即可」：随机 18 位数字凑出合法校验位的概率约 1/11，
     * 只校验校验位会让「乱填」通过率过高。地址码先挡掉一大半。
     */
    static final int[] CITY_CODES = {
            11, 12, 13, 14, 15, 21, 22, 23, 31, 32, 33, 34, 35, 36, 37,
            41, 42, 43, 44, 45, 46, 50, 51, 52, 53, 54, 61, 62, 63, 64, 65,
            71, 81, 82, 91
    };

    /** 每位加权因子（GB11643-1999）。 */
    private static final int[] POWER = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};

    /** 余数 → 校验位（下标即余数 0..10）。 */
    private static final String[] CHECK_CODES = {"1", "0", "x", "9", "8", "7", "6", "5", "4", "3", "2"};

    private static final int LEN_15 = 15;

    private static final int LEN_18 = 18;

    private static final DateTimeFormatter BIRTH_18 = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 15 位号码的出生日期：{@code yyMMdd}。
     *
     * <p><b>必须用 {@code appendValueReduced} 指定 1900 基准</b>：默认的 {@code yy} 把 00–99
     * 映射到 2000–2099，于是 {@code 860311} 会解析成 <b>2086</b> 年 —— 一个 1986 年出生的人
     * 会被算成「还没出生」。这类错误不会抛异常，只会让成年判定恒为 true/false。
     */
    private static final DateTimeFormatter BIRTH_15 = new DateTimeFormatterBuilder()
            .appendValueReduced(ChronoField.YEAR, 2, 2, 1900)
            .appendPattern("MMdd")
            .toFormatter();

    /** 成年年龄。改它等于改「防沉迷的口径」，必须与运营确认。 */
    private static final int ADULT_AGE = 18;

    private IdCardUtil() {
    }

    /**
     * 号码格式是否合法（15 或 18 位；其它长度一律 {@code false}）。
     *
     * <p>注意它<b>只</b>看格式：号码合法不代表真实存在，实名核验是另一件事
     * （{@link IdCardValidator}）。
     */
    public static boolean isIdCardRight(String idCard) {
        if (idCard == null || idCard.isEmpty()) {
            return false;
        }
        if (idCard.length() == LEN_15) {
            return validate15(idCard);
        }
        if (idCard.length() == LEN_18) {
            return validate18(idCard);
        }
        return false;
    }

    /**
     * 相对 {@code now} 是否已成年。
     *
     * <p>拿不到生日（号码非法 / 长度不对）时返回 {@code false} —— 与「未成年」同一处置，
     * 因为防沉迷链路对「未成年」和「号码坏了」的处理是一样的（都不放行）。
     */
    public static boolean isAdult(Date now, String idCard) {
        if (now == null) {
            return false;
        }
        return now.getTime() >= getAdultTimeMs(idCard);
    }

    /**
     * 满 18 岁那一毫秒的时间戳；拿不到生日时返回 {@link Long#MAX_VALUE}
     * （于是 {@link #isAdult} 恒 {@code false}）。
     */
    public static long getAdultTimeMs(String idCard) {
        LocalDate birth = getBirthDate(idCard);
        if (birth == null) {
            return Long.MAX_VALUE;
        }
        return birth.plusYears(ADULT_AGE).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * 从号码里取出生日期；号码不合法或日期不存在（例如 2 月 30 日）时返回 {@code null}。
     *
     * <p>用 {@link DateTimeFormatter} 的严格解析：{@code 20200230} 这种「格式对、日期不存在」
     * 必须被拒，否则一个乱填的号码能通过格式校验。
     */
    public static LocalDate getBirthDate(String idCard) {
        if (idCard == null) {
            return null;
        }
        try {
            if (idCard.length() == LEN_18) {
                return LocalDate.parse(idCard.substring(6, 14), BIRTH_18);
            }
            if (idCard.length() == LEN_15) {
                return LocalDate.parse(idCard.substring(6, 12), BIRTH_15);
            }
        } catch (DateTimeParseException | NumberFormatException e) {
            return null;
        }
        return null;
    }

    private static boolean validate18(String idCard) {
        String head17 = idCard.substring(0, 17);
        if (!isDigital(head17)) {
            return false;
        }
        if (!checkProvince(head17.substring(0, 2))) {
            return false;
        }
        if (getBirthDate(idCard) == null) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < POWER.length; i++) {
            sum += (head17.charAt(i) - '0') * POWER[i];
        }
        String expected = CHECK_CODES[sum % 11];
        return expected.equalsIgnoreCase(idCard.substring(17));
    }

    private static boolean validate15(String idCard) {
        if (!isDigital(idCard)) {
            return false;
        }
        if (!checkProvince(idCard.substring(0, 2))) {
            return false;
        }
        return getBirthDate(idCard) != null;
    }

    private static boolean checkProvince(String provinceId) {
        int id = Integer.parseInt(provinceId);
        for (int code : CITY_CODES) {
            if (code == id) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDigital(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return !text.isEmpty();
    }
}
