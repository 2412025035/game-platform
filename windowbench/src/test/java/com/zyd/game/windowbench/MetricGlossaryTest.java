package com.zyd.game.windowbench;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * 词典的英文完整性守卫。
 * <p>
 * 报告支持中 / 英切换，英文文案登记在 {@link MetricGlossary#english(String)} 里。
 * 新增指标只补中文、忘了补英文时，报告会静默显示中文（不会抛异常）——
 * 那种“看起来能用、其实没翻译”的退化只能靠用例挡住。
 */
public class MetricGlossaryTest {

    @Test
    public void everyEntryHasEnglishTitleAndMeaning() {
        assertEquals("英文条目数必须等于全部条目数（新增指标要在 ENGLISH 里登记）",
                MetricGlossary.all().size(), MetricGlossary.englishCount());
        for (MetricGlossary.Entry entry : MetricGlossary.all()) {
            MetricGlossary.En en = MetricGlossary.english(entry.name());
            assertFalse("缺少英文标题: " + entry.name(), en.title().isBlank());
            assertFalse("缺少英文说明: " + entry.name(), en.meaning().isBlank());
            // howToRead 允许为空：少数条目（例如 command）中文本来就是空说明。
        }
    }
}
