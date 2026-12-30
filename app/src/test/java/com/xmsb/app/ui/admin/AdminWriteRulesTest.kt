package com.xmsb.app.ui.admin

import com.xmsb.app.data.model.AdminSite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 管理台写入前端校验：站点/账号边界、trim 规则、接口型站点豁免与密码策略。 */
class AdminWriteRulesTest {

    private fun siteOk(form: AdminSiteForm, editing: AdminSite? = null): PreparedSiteForm {
        val result = AdminWriteRules.checkSite(form, editing)
        assertTrue("expected valid but was $result", result is SiteFormCheck.Valid)
        return (result as SiteFormCheck.Valid).value
    }

    private fun siteInvalid(form: AdminSiteForm, editing: AdminSite? = null): String {
        val result = AdminWriteRules.checkSite(form, editing)
        assertTrue("expected invalid but was $result", result is SiteFormCheck.Invalid)
        return (result as SiteFormCheck.Invalid).message
    }

    private fun userOk(form: AdminUserForm): PreparedUserForm {
        val result = AdminWriteRules.checkUser(form)
        assertTrue("expected valid but was $result", result is UserFormCheck.Valid)
        return (result as UserFormCheck.Valid).value
    }

    private fun userInvalid(form: AdminUserForm): String {
        val result = AdminWriteRules.checkUser(form)
        assertTrue("expected invalid but was $result", result is UserFormCheck.Invalid)
        return (result as UserFormCheck.Invalid).message
    }

    @Test
    fun newSiteFormUsesServerDefaults() {
        val form = AdminWriteRules.newSiteForm()
        assertEquals("Asia/Shanghai", form.timezone)
        assertEquals("//li", form.itemXpath)
        assertEquals(".//a", form.titleXpath)
        assertEquals(".//a/@href", form.urlXpath)
        assertTrue(form.enabled)
        assertTrue(!form.render)
    }

    @Test
    fun createSiteTrimsAllFieldsAndKeepsSwitches() {
        val form = AdminSiteForm(
            name = "  demo  ",
            listUrl = "  https://example.com/list  ",
            category = "  科技  ",
            region = "  江西  ",
            timezone = "  Asia/Shanghai  ",
            itemXpath = "  //li  ",
            titleXpath = "  .//a  ",
            urlXpath = "  .//a/@href  ",
            dateXpath = "  .//time  ",
            render = true,
            enabled = false,
        )
        val value = siteOk(form)
        assertEquals("demo", value.name)
        assertEquals("https://example.com/list", value.listUrl)
        assertEquals("科技", value.category)
        assertEquals("江西", value.region)
        assertEquals("Asia/Shanghai", value.timezone)
        assertEquals("//li", value.itemXpath)
        assertEquals(".//a", value.titleXpath)
        assertEquals(".//a/@href", value.urlXpath)
        assertEquals(".//time", value.dateXpath)
        assertTrue(value.render)
        assertTrue(!value.enabled)
    }

    @Test
    fun nameProblemRules() {
        assertEquals("站点标识（name）不能为空", AdminWriteRules.nameProblem(""))
        assertNotNull(AdminWriteRules.nameProblem("a".repeat(101)))
        assertNull(AdminWriteRules.nameProblem("a".repeat(100)))
        assertNotNull(AdminWriteRules.nameProblem("a/b"))
        assertNotNull(AdminWriteRules.nameProblem("a\\b"))
        assertNotNull(AdminWriteRules.nameProblem("."))
        assertNotNull(AdminWriteRules.nameProblem(".."))
        assertNull(AdminWriteRules.nameProblem("demo"))
    }

    @Test
    fun createSiteRejectsBadNameBeforeOtherFields() {
        val msg = siteInvalid(AdminSiteForm(name = "  ", listUrl = "bad"))
        assertEquals("站点标识（name）不能为空", msg)
        assertEquals(
            "站点标识（name）不能包含 / 或 \\",
            siteInvalid(AdminSiteForm(name = "a/b", listUrl = "https://example.com")),
        )
    }

    @Test
    fun listUrlProblemRules() {
        assertEquals("列表地址（list_url）不能为空", AdminWriteRules.listUrlProblem(""))
        assertNotNull(AdminWriteRules.listUrlProblem("ftp://example.com"))
        assertNotNull(AdminWriteRules.listUrlProblem("example.com"))
        assertNotNull(AdminWriteRules.listUrlProblem("https://" + "a".repeat(2041)))
        assertNull(AdminWriteRules.listUrlProblem("http://example.com"))
        assertNull(AdminWriteRules.listUrlProblem("HTTPS://example.com"))
        assertNull(AdminWriteRules.listUrlProblem("https://" + "a".repeat(2040)))
    }

    @Test
    fun normalSiteValidatesXpathLengthAfterTrim() {
        val base = AdminSiteForm(name = "demo", listUrl = "https://example.com")
        assertEquals(
            "条目 XPath（item_xpath）不能超过 1000 个字符",
            siteInvalid(base.copy(itemXpath = "x".repeat(1001))),
        )
        assertEquals(
            "标题 XPath（title_xpath）不能超过 1000 个字符",
            siteInvalid(base.copy(titleXpath = "x".repeat(1001))),
        )
        assertEquals(
            "链接 XPath（url_xpath）不能超过 1000 个字符",
            siteInvalid(base.copy(urlXpath = "x".repeat(1001))),
        )
        assertEquals(
            "日期 XPath（date_xpath）不能超过 1000 个字符",
            siteInvalid(base.copy(dateXpath = "x".repeat(1001))),
        )
        val atLimit = siteOk(base.copy(itemXpath = "  " + "x".repeat(1000) + "  "))
        assertEquals(1000, atLimit.itemXpath.length)
    }

    @Test
    fun categoryRegionTimezoneLimits() {
        val base = AdminSiteForm(name = "demo", listUrl = "https://example.com")
        assertEquals(
            "分类（category）不能超过 50 个字符",
            siteInvalid(base.copy(category = "分".repeat(51))),
        )
        assertEquals(
            "地区（region）不能超过 100 个字符",
            siteInvalid(base.copy(region = "r".repeat(101))),
        )
        assertEquals(
            "时区（timezone）不能超过 100 个字符",
            siteInvalid(base.copy(timezone = "t".repeat(101))),
        )
        siteOk(base.copy(category = "分".repeat(50), region = "r".repeat(100), timezone = "t".repeat(100)))
    }

    @Test
    fun editNormalSiteSkipsNameButUsesTrimmedFormFields() {
        val editing = AdminSite(name = "old", listUrl = "https://example.com", hasApi = false)
        val value = siteOk(AdminSiteForm(name = "", listUrl = " https://example.com/new "), editing)
        assertEquals("", value.name)
        assertEquals("https://example.com/new", value.listUrl)
        assertEquals(
            "列表地址（list_url）不能为空",
            siteInvalid(AdminSiteForm(name = "old", listUrl = "   "), editing),
        )
    }

    @Test
    fun editApiSiteSkipsUrlAndXpathsButStillValidatesEditableFields() {
        val editing = AdminSite(name = "api", hasApi = true)
        val form = AdminSiteForm(
            name = "",
            listUrl = "not-a-url",
            category = " 资讯 ",
            region = " 全国 ",
            timezone = " Asia/Shanghai ",
            itemXpath = "x".repeat(1001),
            titleXpath = "y".repeat(1001),
            urlXpath = "z".repeat(1001),
            dateXpath = "d".repeat(1001),
            render = true,
            enabled = false,
        )
        val value = siteOk(form, editing)
        assertEquals("not-a-url", value.listUrl)
        assertEquals(1001, value.itemXpath.length)
        assertEquals(1001, value.titleXpath.length)
        assertEquals(1001, value.urlXpath.length)
        assertEquals(1001, value.dateXpath.length)
        assertEquals("资讯", value.category)
        assertEquals("全国", value.region)
        assertEquals("Asia/Shanghai", value.timezone)
        assertTrue(value.render)
        assertTrue(!value.enabled)
        assertEquals(
            "分类（category）不能超过 50 个字符",
            siteInvalid(form.copy(category = "c".repeat(51)), editing),
        )
    }

    @Test
    fun checkUserTrimsTextFieldsButNeverPassword() {
        val rawPassword = " Abcd1234 "
        val value = userOk(
            AdminUserForm(
                username = "  alice  ",
                displayName = "  爱丽丝  ",
                department = "  科技处  ",
                role = "  admin  ",
                password = rawPassword,
            ),
        )
        assertEquals("alice", value.username)
        assertEquals("爱丽丝", value.displayName)
        assertEquals("科技处", value.department)
        assertEquals("admin", value.role)
        assertEquals(rawPassword, value.password)
    }

    @Test
    fun checkUserEmptyPasswordIsValidAndMeansServerGeneratesTempPassword() {
        val value = userOk(AdminUserForm(username = "bob", password = ""))
        assertEquals("", value.password)
        assertEquals("user", value.role)
    }

    @Test
    fun checkUserFieldLimitsAndRole() {
        assertEquals("用户名（username）不能为空", userInvalid(AdminUserForm(username = "   ")))
        assertEquals(
            "用户名（username）不能超过 64 个字符",
            userInvalid(AdminUserForm(username = "u".repeat(65))),
        )
        assertEquals(
            "显示名称（display_name）不能超过 64 个字符",
            userInvalid(AdminUserForm(username = "bob", displayName = "名".repeat(65))),
        )
        assertEquals(
            "部门（department）不能超过 64 个字符",
            userInvalid(AdminUserForm(username = "bob", department = "部".repeat(65))),
        )
        assertEquals("角色只能是普通用户或管理员", userInvalid(AdminUserForm(username = "bob", role = "guest")))
        userOk(
            AdminUserForm(
                username = "u".repeat(64),
                displayName = "名".repeat(64),
                department = "部".repeat(64),
                role = "user",
            ),
        )
    }

    @Test
    fun passwordProblemRules() {
        assertNull(AdminWriteRules.passwordProblem(""))
        assertNull(AdminWriteRules.passwordProblem("Abcd123!"))
        assertNull(AdminWriteRules.passwordProblem("Abcd123 "))
        assertNull(AdminWriteRules.passwordProblem("中文中文中文a1,A"))
        assertEquals("初始密码至少 8 位", AdminWriteRules.passwordProblem("Abcd123"))
        assertEquals(
            "初始密码不能超过 200 个字符",
            AdminWriteRules.passwordProblem("Aa1!" + "x".repeat(197)),
        )
        assertEquals("初始密码需包含至少一个大写字母", AdminWriteRules.passwordProblem("abcdefg1"))
        assertEquals("初始密码需包含至少一个小写字母", AdminWriteRules.passwordProblem("ABCDEFG1"))
        assertEquals("初始密码需包含至少一个数字", AdminWriteRules.passwordProblem("Abcdefgh"))
        assertEquals("初始密码需包含至少一个特殊字符", AdminWriteRules.passwordProblem("Abcd1234"))
        assertEquals("初始密码需包含至少一个特殊字符", AdminWriteRules.passwordProblem("中文中文中文A1a"))
        assertEquals("初始密码需包含至少一个大写字母", AdminWriteRules.passwordProblem("        "))
        assertNull(AdminWriteRules.passwordProblem("Aa1!" + "x".repeat(196)))
    }

    @Test
    fun checkUserPropagatesPasswordProblem() {
        assertEquals(
            "初始密码至少 8 位",
            userInvalid(AdminUserForm(username = "bob", password = "Ab1!")),
        )
    }
}
