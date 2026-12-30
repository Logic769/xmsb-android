package com.xmsb.app.ui.common

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan

/**
 * 在文本中高亮命中的检索词（忽略大小写、不重叠，重复词只标一次）。
 * 返回 CharSequence；没有任何命中时原样返回。
 */
fun highlightTerms(text: String, terms: List<String>, color: Int): CharSequence {
    if (text.isEmpty() || terms.isEmpty()) return text
    val covered = BooleanArray(text.length)
    val spans = ArrayList<Pair<Int, Int>>()
    // 长词优先：避免「项目申报」里的「申报」先被短词占位（对齐网页端按长度降序）
    val ordered = terms.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    for (term in ordered) {
        var from = 0
        while (from <= text.length - term.length) {
            val idx = text.indexOf(term, from, ignoreCase = true)
            if (idx < 0) break
            val end = idx + term.length
            var free = true
            for (i in idx until end) {
                if (covered[i]) {
                    free = false
                    break
                }
            }
            if (free) {
                for (i in idx until end) covered[i] = true
                spans.add(idx to end)
            }
            from = idx + 1
        }
    }
    if (spans.isEmpty()) return text
    val sp = SpannableString(text)
    for ((start, end) in spans) {
        sp.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return sp
}
