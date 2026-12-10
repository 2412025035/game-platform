package com.zyd.game.gameserver.user.idcard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.LocalDate;
import java.util.Date;

import org.junit.Test;

/**
 * {@link IdCardUtil} 与 {@link HttpIdCardValidator#parse(String)} 的判据守卫。
 *
 * <h2>为什么值得测</h2>
 * 这两个函数在<b>登录与防沉迷</b>链路上：判错一个方向都有实际后果 ——
 * 把非法号码判成合法，等于实名核验形同虚设；把合法号码判成非法，用户根本进不来。
 * 而它们的失败方式很安静（返回 boolean / 结果码，不抛异常），所以必须把边界固定在用例里。
 *
 * <h2>敏感性（1:1）</h2>
 * <ul>
 *   <li>把 {@code validate18} 里的校验位比较删掉 → {@link #rejectsWrongCheckDigit()} 红；</li>
 *   <li>把 {@code getBirthDate} 的严格解析换成宽松解析 → {@link #rejectsImpossibleBirthday()} 红；</li>
 *   <li>把 {@code parse} 的「{@code code != 0}」分支删掉 → {@link #codeNonZeroMeansNotExists()} 红。</li>
 * </ul>
 */
public class IdCardUtilTest {

    /** 校验位算出来是 x：地址码 110105 + 19491231 + 002，加权和 167，167 % 11 = 2 → x。 */
    private static final String VALID_18 = "11010519491231002x";

    /** 15 位老号码：110105 + 491231 + 002。 */
    private static final String VALID_15 = "110105491231002";

    @Test
    public void acceptsValid18And15() {
        assertTrue("18 位合法号码必须通过", IdCardUtil.isIdCardRight(VALID_18));
        assertTrue("校验位大小写都要接受", IdCardUtil.isIdCardRight(VALID_18.toUpperCase()));
        assertTrue("15 位合法号码必须通过", IdCardUtil.isIdCardRight(VALID_15));
    }

    @Test
    public void rejectsWrongCheckDigit() {
        assertFalse("校验位不对必须拒", IdCardUtil.isIdCardRight("110105194912310021"));
    }

    @Test
    public void rejectsImpossibleBirthday() {
        assertFalse("不存在的日期必须拒（月份 13）", IdCardUtil.isIdCardRight("110105194913310021"));
    }

    @Test
    public void rejectsUnknownProvinceAndBadLength() {
        assertFalse("地址码 00 不在白名单", IdCardUtil.isIdCardRight("00010519491231002x"));
        assertFalse("长度不对必须拒", IdCardUtil.isIdCardRight("12345"));
        assertFalse("null 必须拒（不抛异常）", IdCardUtil.isIdCardRight(null));
        assertFalse("空串必须拒", IdCardUtil.isIdCardRight(""));
        assertFalse("前 17 位含字母必须拒", IdCardUtil.isIdCardRight("1101051949123100ax"));
    }

    @Test
    public void adultBoundaryIsTheExactMoment() {
        long adultMs = IdCardUtil.getAdultTimeMs(VALID_18);
        assertEquals("生日必须是 1949-12-31", LocalDate.of(1949, 12, 31), IdCardUtil.getBirthDate(VALID_18));
        assertFalse("满 18 岁前一毫秒不算成年", IdCardUtil.isAdult(new Date(adultMs - 1), VALID_18));
        assertTrue("满 18 岁那一刻就算成年", IdCardUtil.isAdult(new Date(adultMs), VALID_18));
    }

    @Test
    public void fifteenDigitBirthYearIs1900Based() {
        assertEquals("15 位的 yy 必须按 19xx 解释（否则 491231 会变成 2049 年）",
                LocalDate.of(1949, 12, 31), IdCardUtil.getBirthDate(VALID_15));
    }

    @Test
    public void invalidIdIsNeverAdult() {
        assertFalse("拿不到生日时按未成年处理", IdCardUtil.isAdult(new Date(), "abc"));
        assertEquals("拿不到生日时返回 MAX_VALUE", Long.MAX_VALUE, IdCardUtil.getAdultTimeMs("abc"));
        assertNull("拿不到生日时返回 null", IdCardUtil.getBirthDate("abc"));
    }

    @Test
    public void parseMapsThirdPartyResponses() {
        assertEquals(ValidateResult.ID_CARD_CORRECT,
                HttpIdCardValidator.parse("{\"code\":0,\"result\":{\"res\":1}}"));
        assertEquals(ValidateResult.NAME_OR_ID_CARD_ERROR,
                HttpIdCardValidator.parse("{\"code\":0,\"result\":{\"res\":3}}"));
        assertEquals("看不懂的结构要与「不一致」区分开", ValidateResult.UN_DEFINE_THIRD_SERVICE_RESULT,
                HttpIdCardValidator.parse("not-json"));
        assertEquals("缺 res 字段同理", ValidateResult.UN_DEFINE_THIRD_SERVICE_RESULT,
                HttpIdCardValidator.parse("{\"code\":0}"));
    }

    @Test
    public void codeNonZeroMeansNotExists() {
        assertEquals(ValidateResult.ID_CARD_NOT_EXISTS,
                HttpIdCardValidator.parse("{\"code\":10001,\"msg\":\"no such id\"}"));
    }

    @Test
    public void validatorRejectsBadParamsBeforeCallingOut() {
        // URL 故意给空：若实现先发请求，会拿到 VALIDATOR_INNER_ERROR 而不是 PARAM_ERROR
        IdCardValidator validator = HttpIdCardValidator.of(org.slf4j.LoggerFactory.getLogger("test"),
                () -> "", () -> "", 8);
        assertEquals(ValidateResult.PARAM_ERROR, validator.validate("", VALID_18));
        assertEquals(ValidateResult.PARAM_ERROR, validator.validate("张三", "abc"));
        assertEquals("没配地址不是「校验失败」，要单独区分", ValidateResult.VALIDATOR_INNER_ERROR,
                validator.validate("张三", VALID_18));
    }
}
