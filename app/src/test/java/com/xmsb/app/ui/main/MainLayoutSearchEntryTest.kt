package com.xmsb.app.ui.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 主壳布局回归：搜索入口只在顶栏搜索胶囊/首页，不再在底栏重复放置搜索 tab。
 */
class MainLayoutSearchEntryTest {
    private val appDir: File by lazy {
        listOf(File("."), File("app"), File("androidapp/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/res/layout/activity_main.xml").isFile }
            ?: error("cannot locate app module from ${File(".").absolutePath}")
    }

    private val root: Element by lazy {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.newDocumentBuilder()
            .parse(File(appDir, "src/main/res/layout/activity_main.xml"))
            .documentElement
    }

    private fun findById(node: Element, id: String): Element? {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.getAttribute("android:id") == "@+id/$id") return child
            findById(child, id)?.let { return it }
        }
        return null
    }

    private fun directChildIds(node: Element): List<String> {
        val ids = mutableListOf<String>()
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            val id = child.getAttribute("android:id")
            if (id.startsWith("@+id/")) ids += id.removePrefix("@+id/")
        }
        return ids
    }

    @Test
    fun bottomBarHasFourContentTabsWithoutSearch() {
        val tabs = findById(root, "bottomBarTabs")
        assertNotNull("bottomBarTabs 必须保留", tabs)
        assertEquals(
            listOf("navHome", "navCategory", "navTodo", "navProfile"),
            directChildIds(tabs!!),
        )
        assertNull("底栏不得再有 navSearch", findById(root, "navSearch"))
    }

    @Test
    fun topBarSearchPillRemainsTheSearchEntry() {
        val topBar = findById(root, "llTopBar")
        assertNotNull("顶栏必须保留", topBar)
        val searchPill = findById(topBar!!, "llSearchPill")
        assertNotNull("顶栏搜索胶囊必须保留", searchPill)
        assertTrue("搜索胶囊应可点击", searchPill!!.getAttribute("android:clickable") == "true")
        val activity = File(appDir, "src/main/java/com/xmsb/app/ui/main/MainActivity.kt").readText()
        assertTrue("顶栏搜索胶囊必须绑定统一搜索入口", activity.contains("binding.llSearchPill.setOnClickListener { openSearchEntry() }"))
        assertTrue("代码不得再引用已移除的 navSearch", !activity.contains("navSearch"))
    }
}
