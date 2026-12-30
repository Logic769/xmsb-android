package com.xmsb.app.constants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 业务词表：大类与来源 id 的中文名映射（与网页端/后端一致，未知值降级显示）。 */
class AppVocabTest {

    @Test
    fun categoryOrderAndNamesMatchWebVocab() {
        assertEquals(
            listOf(
                "project_application",
                "industry_policy",
                "talent_application",
                "enterprise_certification",
                "funding_subsidy",
                "other",
            ),
            Categories.ORDER,
        )
        val names = Categories.ORDER.map { Categories.name(it) }
        assertEquals(
            listOf("项目申报", "行业政策", "人才申报", "企业资质申报", "资金补贴", "其他"),
            names,
        )
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun categoryNameTrimsAndFallsBackToTrimmedId() {
        assertEquals("", Categories.name(null))
        assertEquals("", Categories.name(""))
        assertEquals("", Categories.name("   "))
        assertEquals("项目申报", Categories.name(" project_application "))
        assertEquals("custom_category", Categories.name("custom_category"))
        assertEquals("custom_category", Categories.name("  custom_category  "))
        assertEquals("其他", Categories.name("其他"))
    }

    @Test
    fun sourceNameMapsKnownProviders() {
        assertEquals("上海市科学技术委员会", SourceNames.name("stcsm_xmsb"))
        assertEquals("科技部（国家科技管理信息系统）", SourceNames.name("most_kjjh"))
        assertEquals("科技部（国家科技管理信息系统）", SourceNames.name("most_sbtz"))
        assertEquals("江西省科学技术厅", SourceNames.name("jiangxi_kjt_tzgg"))
        assertEquals("上海市科学技术委员会", SourceNames.name(" stcsm_xmsb "))
    }

    @Test
    fun sourceNameEmptyAndUnknownFallbacks() {
        assertEquals("未知来源", SourceNames.name(null))
        assertEquals("未知来源", SourceNames.name(""))
        assertEquals("未知来源", SourceNames.name("   "))
        assertEquals("brand_new_source", SourceNames.name("brand_new_source"))
        assertEquals("brand_new_source", SourceNames.name("  brand_new_source  "))
        assertTrue(SourceNames.name("stcsm_xmsb").isNotBlank())
    }
}
