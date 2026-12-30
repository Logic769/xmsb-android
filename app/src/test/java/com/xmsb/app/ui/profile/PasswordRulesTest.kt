package com.xmsb.app.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 密码复杂度 5 项规则：与网页端/后端同口径（中文算字母，空格算特殊字符）。 */
class PasswordRulesTest {

    private val labels = listOf("至少 8 位", "包含大写字母", "包含小写字母", "包含数字", "包含特殊字符")

    @Test
    fun checkReturnsFiveRulesInFixedOrder() {
        val rules = PasswordRules.check("Abcd1234")
        assertEquals(labels, rules.map { it.label })
        assertEquals(listOf(true, true, true, true, false), rules.map { it.ok })
    }

    @Test
    fun allOkRequiresEveryRule() {
        assertTrue(PasswordRules.allOk("Abcd123!"))
        assertTrue(PasswordRules.allOk("Abcd123 "))
        assertFalse(PasswordRules.allOk("Abcd1234"))
        assertFalse(PasswordRules.allOk("abcdef1!"))
        assertFalse(PasswordRules.allOk(""))
    }

    @Test
    fun exactlyEightCharactersPassesLengthCheck() {
        val ok = PasswordRules.check("Abcdef1!")
        assertTrue(ok.all { it.ok })
        val short = PasswordRules.check("Abcde1!")
        assertFalse(short.first().ok)
    }

    @Test
    fun eachMissingCategoryFlipsOnlyItsRule() {
        val noUpper = PasswordRules.check("abcdef1!")
        assertEquals(1, noUpper.count { !it.ok })
        assertEquals(1, noUpper.indexOfFirst { !it.ok })
        val noLower = PasswordRules.check("ABCDEF1!")
        assertEquals(1, noLower.count { !it.ok })
        assertEquals(2, noLower.indexOfFirst { !it.ok })
        val noDigit = PasswordRules.check("Abcdefg!")
        assertEquals(1, noDigit.count { !it.ok })
        assertEquals(3, noDigit.indexOfFirst { !it.ok })
        val noSpecial = PasswordRules.check("Abcd1234")
        assertEquals(1, noSpecial.count { !it.ok })
        assertEquals(4, noSpecial.indexOfFirst { !it.ok })
    }

    @Test
    fun chineseCountsAsLettersAndSpaceCountsAsSpecial() {
        val chinese = PasswordRules.check("中文中文中A1a")
        assertTrue(chinese[0].ok)
        assertTrue(chinese[1].ok)
        assertTrue(chinese[2].ok)
        assertTrue(chinese[3].ok)
        assertFalse(chinese[4].ok)
        val withSpace = PasswordRules.check("Abcd123 ")
        assertEquals(listOf(true, true, true, true, true), withSpace.map { it.ok })
    }
}
