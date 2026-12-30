package cn.tingmo.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterScopeTest {
    @Test
    fun classifiesShortNonStorySectionsWithReasons() {
        assertEquals("目录", extraReason("Contents page", "海港\n灯塔", "toc"))
        assertEquals("版权与出版信息", extraReason("第二页", "书名", "copyright-page"))
        assertEquals("封面与扉页", extraReason("书影", "小船", "titlepage"))
        assertEquals("", extraReason("第七章", "小船", "titlepage"))
        assertEquals("目录", extraReason("【目录】", "第一章\n第二章"))
        assertEquals("目录", extraReason("[Table of Contents]", "One\nTwo"))
        assertEquals("封面与扉页", extraReason("扉页", "晚风"))
        assertEquals("封面与扉页", extraReason("标题", "渡口\n插 画／佚名"))
        assertEquals("制作名单", extraReason("制作信息", "作者：佚名\n译者：佚名\n仅供试读。请支持正版。"))
        assertEquals("制作名单", extraReason("附录", "录入：甲\n排版：乙"))
        assertEquals("版权与出版信息", extraReason("出版说明", "© 2024"))
        assertEquals("版权与出版信息", extraReason("书讯", "版权所有。\n出版社：甲\n定价：乙\n请支持正版。"))
        assertEquals("广告", extraReason("新刊预告", "下月发售"))
    }

    @Test
    fun preservesNarrativeEvenWhenItMentionsPublishingOrAdvertising() {
        for (name in listOf("第十章", "序章", "楔子", "终章", "番外", "后记", "Epilogue", "Chapter 1")) {
            assertEquals(name, "", extraReason(name, "校对：甲\n排版：乙\nISBN 123456"))
        }
        assertEquals("", extraReason("广告", "天快亮了。"))
        assertEquals("", extraReason("目录", "门开了。是谁？"))
        assertEquals("", extraReason("版权", "“版权所有”\n制作：甲\n排版：乙"))
        assertEquals("", extraReason("封面", "「她会回来吗？」"))
        assertEquals("", extraReason("封面", "作者的故事。还未结束。"))
        assertEquals("", extraReason("标题", "她指着插画问：「像吗？」"))
        assertEquals("", extraReason("小镇", "立即阅读"))
    }

    @Test
    fun respectsBlankAndLengthBoundaries() {
        assertEquals("", extraReason("目录", " \n\t"))
        assertEquals("目录", extraReason("目录", "章".repeat(3000)))
        assertEquals("", extraReason("目录", "章".repeat(3001)))
        assertEquals("封面与扉页", extraReason("扉页", "春".repeat(320)))
        assertEquals("", extraReason("扉页", "春".repeat(321)))
    }
}
