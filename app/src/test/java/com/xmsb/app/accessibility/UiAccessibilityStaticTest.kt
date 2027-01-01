package com.xmsb.app.accessibility

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * WP6：布局触控目标与对话框焦点静态校验（JVM 可测部分）。
 * 注意：不替代 TalkBack/真机/AVD 实测，仅防止已列出的 <48dp 控件回归与焦点代码被删除。
 */
class UiAccessibilityStaticTest {

    private val appDir: File by lazy {
        val candidates = listOf(File("."), File("app"), File("androidapp/app"))
        candidates.map { it.absoluteFile }.firstOrNull {
            File(it, "src/main/res/layout/fragment_category.xml").isFile
        } ?: error("cannot locate androidapp/app module from ${File(".").absolutePath}")
    }

    private fun doc(relative: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(appDir, relative))

    private fun findById(document: org.w3c.dom.Document, id: String): Element {
        val nodes = document.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as? Element ?: continue
            if (element.getAttribute("android:id") == "@+id/$id") return element
        }
        error("id not found: $id")
    }

    private fun dpValue(raw: String?): Int? {
        val match = Regex("^(\\d+)dp$").matchEntire(raw?.trim().orEmpty()) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun assertHeightAtLeast(element: Element, minDp: Int, label: String) {
        val values = listOf("android:layout_height", "android:minHeight").mapNotNull { dpValue(element.getAttribute(it)) }
        assertTrue("$label 高度应 >= ${minDp}dp，实际 $values", values.any { it >= minDp })
    }

    private fun assertMinHeightAtLeast(element: Element, minDp: Int, label: String) {
        val value = dpValue(element.getAttribute("android:minHeight"))
        assertTrue("$label minHeight 应 >= ${minDp}dp，实际 $value", value != null && value >= minDp)
    }

    private fun assertMinWidthAtLeast(element: Element, minDp: Int, label: String) {
        val value = dpValue(element.getAttribute("android:minWidth"))
        assertTrue("$label minWidth 应 >= ${minDp}dp，实际 $value", value != null && value >= minDp)
    }

    /** 从 marker 后第一个 '{' 起按花括号配对截取完整代码块（含嵌套 lambda）。 */
    private fun blockStartingAt(source: String, marker: String): String {
        val markerIndex = source.indexOf(marker)
        assertTrue("缺少 $marker", markerIndex >= 0)
        val open = source.indexOf('{', markerIndex)
        assertTrue("$marker 后应存在代码块", open >= 0)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("代码块未闭合: $marker")
    }

    /** 返回 marker 每次出现后第一个 '{' 起的完整代码块（用于同文件存在多个同名监听器）。 */
    private fun blocksStartingAt(source: String, marker: String): List<String> {
        val blocks = mutableListOf<String>()
        var from = 0
        while (true) {
            val markerIndex = source.indexOf(marker, from)
            if (markerIndex < 0) break
            val open = source.indexOf('{', markerIndex)
            if (open >= 0) {
                var depth = 0
                for (i in open until source.length) {
                    when (source[i]) {
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                blocks += source.substring(open, i + 1)
                                break
                            }
                        }
                    }
                }
            }
            from = markerIndex + marker.length
        }
        return blocks
    }

    @Test
    fun listedTouchTargetsAreAtLeast48dp() {
        val category = doc("src/main/res/layout/fragment_category.xml")
        assertHeightAtLeast(findById(category, "llFilterButton"), 48, "category/llFilterButton")
        assertMinHeightAtLeast(findById(category, "llFilterButton"), 48, "category/llFilterButton")

        val search = doc("src/main/res/layout/fragment_search.xml")
        assertHeightAtLeast(findById(search, "llFilterButton"), 48, "search/llFilterButton")
        assertMinHeightAtLeast(findById(search, "llFilterButton"), 48, "search/llFilterButton")

        val homeDist = doc("src/main/res/layout/item_home_dist.xml")
        assertMinWidthAtLeast(findById(homeDist, "tvCount"), 48, "home_dist/tvCount")
        assertMinHeightAtLeast(homeDist.documentElement as Element, 48, "home_dist/root")

        val searchFilter = doc("src/main/res/layout/sheet_search_filter.xml")
        assertMinHeightAtLeast(findById(searchFilter, "cbHighRelevance"), 48, "search_filter/cbHighRelevance")

        val siteEdit = doc("src/main/res/layout/sheet_admin_site_edit.xml")
        assertMinHeightAtLeast(findById(siteEdit, "cbRender"), 48, "site_edit/cbRender")
        assertMinHeightAtLeast(findById(siteEdit, "cbEnabled"), 48, "site_edit/cbEnabled")

        val profile = doc("src/main/res/layout/fragment_profile.xml")
        assertMinHeightAtLeast(findById(profile, "cbSelectAll"), 48, "profile/cbSelectAll")
        assertMinHeightAtLeast(findById(profile, "tvFavBatch"), 48, "profile/tvFavBatch")

        val tempPwd = doc("src/main/res/layout/dialog_admin_temp_password.xml")
        assertHeightAtLeast(findById(tempPwd, "btnCopy"), 48, "temp_password/btnCopy")

        val todo = doc("src/main/res/layout/fragment_todo.xml")
        assertMinHeightAtLeast(findById(todo, "btnRetry"), 48, "todo/btnRetry")
    }

    @Test
    fun errorAndTempPasswordDialogsDeclareExplicitFocusAndRestore() {
        val sources = listOf(
            "src/main/java/com/xmsb/app/ui/admin/AdminSitesFragment.kt",
            "src/main/java/com/xmsb/app/ui/admin/AdminUsersFragment.kt",
            "src/main/java/com/xmsb/app/ui/admin/TempPasswordDialog.kt",
        )
        for (relative in sources) {
            val text = File(appDir, relative).readText()
            assertTrue("$relative 应显式请求初始焦点", text.contains("requestFocus()"))
            assertTrue("$relative 应保存触发控件焦点", text.contains("currentFocus"))
            assertTrue("$relative 应保留 previousFocus", text.contains("previousFocus"))
            val dismissBlocks = blocksStartingAt(text, "setOnDismissListener")
            assertTrue("$relative 应包含 setOnDismissListener 代码块", dismissBlocks.isNotEmpty())
            assertTrue(
                "$relative setOnDismissListener 内应在关闭后恢复 previousFocus 的 requestFocus()",
                dismissBlocks.any {
                    Regex("""previousFocus\s*\?\.\s*takeIf\s*\{[^}]*\}\s*\?\.\s*requestFocus\(\)""")
                        .containsMatchIn(it)
                },
            )
        }
        val tempPwd = File(appDir, sources.last()).readText()
        assertTrue("临时密码弹窗初始焦点应落在主按钮", tempPwd.contains("BUTTON_POSITIVE") && tempPwd.contains("requestFocus()"))
    }

    @Test
    fun adminStaleRefreshEntryIsVisibleFocusableAndWiredToRefresh() {
        for ((layout, id) in listOf(
            "src/main/res/layout/fragment_admin_sites.xml" to "btnStaleRefresh",
            "src/main/res/layout/fragment_admin_users.xml" to "btnStaleRefresh",
        )) {
            val element = findById(doc(layout), id)
            assertTrue("$layout/$id 应可点击", element.getAttribute("android:clickable") == "true")
            assertTrue("$layout/$id 应可聚焦", element.getAttribute("android:focusable") == "true")
            assertTrue("$layout/$id 应提供 contentDescription", element.getAttribute("android:contentDescription").isNotBlank())
            assertHeightAtLeast(element, 48, "$layout/$id")
        }
        val sources = listOf(
            "src/main/java/com/xmsb/app/ui/admin/AdminSitesFragment.kt",
            "src/main/java/com/xmsb/app/ui/admin/AdminUsersFragment.kt",
        )
        for (relative in sources) {
            val text = File(appDir, relative).readText()
            assertTrue("$relative stale 刷新入口应调用 viewModel.refresh()", text.contains("btnStaleRefresh.setOnClickListener { viewModel.refresh() }"))
            assertTrue(
                "$relative 有旧缓存且 stale 时显示刷新入口",
                text.contains("btnStaleRefresh.visibility = if (staleWithCache) View.VISIBLE else View.GONE"),
            )
            val staleBranch = blockStartingAt(text, "staleWithCache -> {")
            val expectedVisible = if (relative.endsWith("AdminSitesFragment.kt")) {
                "b.rvSites.visibility = View.VISIBLE"
            } else {
                "b.rvUsers.visibility = View.VISIBLE"
            }
            assertTrue(
                "$relative stale 缓存分支内必须显式只读展示旧列表",
                staleBranch.contains(expectedVisible) && staleBranch.contains("b.llState.visibility = View.GONE"),
            )
            assertTrue(
                "$relative 错误空态只给重试、不给新增",
                text.contains("showRetry = true, showAdd = false"),
            )
        }
    }
}
