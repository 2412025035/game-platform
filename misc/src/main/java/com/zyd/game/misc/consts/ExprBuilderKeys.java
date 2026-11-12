package com.zyd.game.misc.consts;

/**
 * <b>表达式构建器的类型键</b>：自有实现，取代借来的
 * {@code com.cokutau.game.pjc5.misc.constant.ExprBuilderKeys}（2026-11-11）。
 *
 * <p><b>值是从借来构件的常量池逐个抄出来的，一个都不能改</b>：它们是配置表里
 * {@code exprBuilder} 的类型号，改了等于把配置指向另一个构建器。数值本身没有语义
 * （{@code "42"} 是空洞，借来版就没有），所以不要「顺手重排」。
 *
 * <p>校验方式见 {@code BorrowedConstantParityTest}：反射逐个比对自有类与借来类的
 * {@code public static final String} 字段，值不等就失败。借来构件删掉时那个用例一起删。
 */
public class ExprBuilderKeys {

    public static final String MATERIAL = "0";
    public static final String THING = "1";
    public static final String BAG = "2";
    public static final String UNITPROPERTY = "3";
    public static final String MAIN_FB = "4";
    public static final String EQUIP = "5";
    public static final String COST_CALCULATOR = "6";
    public static final String ITEM_RANDOM_DROP = "7";
    public static final String EXPEDITION = "8";
    public static final String MAIL = "9";
    public static final String ARENA = "10";
    public static final String LOTTERY = "11";
    public static final String ENDLESS_TOWER = "12";
    public static final String THING_STR_PROVIDER = "13";
    public static final String DAILY_FB = "14";
    public static final String MAZE = "15";
    public static final String VIP = "16";
    public static final String ARTIFACT = "17";
    public static final String ARMY = "18";
    public static final String ROBOT = "19";
    public static final String ARMY_SKILL = "20";
    public static final String BUSINESS = "21";
    public static final String SHOP = "22";
    public static final String ACTIVITY = "23";
    public static final String WORLD_LEVEL = "24";
    public static final String HAND_BOOK = "25";
    public static final String PROFESSION = "26";
    public static final String ARMY_BOSS = "27";
    public static final String HERO_SNAPSHOT = "28";
    public static final String GGZJ = "29";
    public static final String ARMY_BOSS_V2 = "30";
    public static final String KILLER = "31";
    public static final String CBZZ = "32";
    public static final String POP_UP = "33";
    public static final String HERO_GROW_UP_ACTIVITY = "34";
    public static final String MATCH_A = "35";
    public static final String HERO_AWAKE = "36";
    public static final String HERO_STAR_UP = "37";
    public static final String ACTIVITY_MILITARY_STRUGGLE = "38";
    public static final String ARMY_WAR = "39";
    public static final String LEGENDARY_WEAPON = "40";
    public static final String YJDX = "41";
    public static final String SGYJ = "43";
    public static final String HERO_AWAKE_1 = "44";
    public static final String LADDER_MATCH_FREE_TIMES = "45";
    public static final String LADDER_MATCH_BUY_TIMES = "46";
    public static final String LADDER_MATCH_HERO_LEVEL = "47";
    public static final String HERO_INJECT = "48";
    public static final String MINE_CAVE = "49";
    public static final String SPECIAL_SPECIAL_GUARANTEED_TIMES = "50";
    public static final String POP_UP_V1 = "51";
    public static final String LIE_ZHUAN = "52";
    public static final String HORSE = "53";
    public static final String MARKET = "54";
    public static final String HORSE_V3 = "55";

    private ExprBuilderKeys() {
    }
}
