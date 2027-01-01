package com.xmsb.app.ui.admin

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.R
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.databinding.ItemAdminSiteBinding

/** 站点卡片列表适配器（M6 第二批）：卡片操作「编辑 / 启用停用 / 删除」；写入中仅重绑对应忙碌行。 */
class AdminSitesAdapter(
    private val onEdit: (AdminSite) -> Unit,
    private val onToggle: (AdminSite) -> Unit,
    private val onDelete: (AdminSite) -> Unit,
) : ListAdapter<AdminSitesAdapter.Row, AdminSitesAdapter.VH>(DIFF) {

    data class Row(val site: AdminSite, val busy: Boolean, val readOnly: Boolean = false)

    fun submit(list: List<AdminSite>, inFlightKeys: Set<String> = emptySet(), readOnly: Boolean = false) {
        submitList(list.map { site ->
            val busy = inFlightKeys.any {
                it == AdminSitesViewModel.toggleKey(site.name) ||
                    it == AdminSitesViewModel.deleteKey(site.name) ||
                    it == AdminSitesViewModel.saveKey(site.name)
            }
            Row(site, busy, readOnly)
        })
    }

    class VH(val b: ItemAdminSiteBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAdminSiteBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = getItem(position)
        val item = row.site
        val busy = row.busy
        val readOnly = row.readOnly
        val b = holder.b
        val ctx = b.root.context
        b.tvSiteName.text = item.name.ifBlank { "未命名站点" }
        b.tvSiteType.text = if (item.hasApi) "接口采集" else "列表抓取"
        b.tvSiteStatus.text = if (item.enabled) "启用" else "停用"
        b.tvSiteStatus.setTextColor(
            ContextCompat.getColor(ctx, if (item.enabled) R.color.score_high else R.color.desc_text),
        )
        b.tvSiteUrl.text = when {
            item.hasApi -> "由接口配置维护"
            item.listUrl.isNotBlank() -> item.listUrl.trim()
            else -> "—"
        }
        val category = item.category.trim().ifBlank { "—" }
        val region = item.region.trim().ifBlank { "—" }
        val timezone = item.timezone.trim().ifBlank { "—" }
        b.tvSiteMeta.text = "分类：$category · 地区：$region · 时区：$timezone"
        b.tvSiteRender.text = "列表渲染：${if (item.render) "需要" else "否"}"

        b.tvSiteBusy.visibility = if (busy) View.VISIBLE else View.INVISIBLE
        b.tvSiteToggle.text = if (item.enabled) "停用" else "启用"
        val actionsEnabled = !busy && !readOnly
        setActionEnabled(b.tvSiteEdit, actionsEnabled)
        setActionEnabled(b.tvSiteToggle, actionsEnabled)
        setActionEnabled(b.tvSiteDelete, actionsEnabled)
        b.tvSiteEdit.setOnClickListener { if (actionsEnabled) onEdit(item) }
        b.tvSiteToggle.setOnClickListener { if (actionsEnabled) onToggle(item) }
        b.tvSiteDelete.setOnClickListener { if (actionsEnabled) onDelete(item) }
    }

    private fun setActionEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
        view.alpha = if (enabled) 1f else 0.4f
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                identity(oldItem.site) == identity(newItem.site)

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = oldItem == newItem

            private fun identity(site: AdminSite): String =
                listOf(site.name, site.listUrl).joinToString("|")
        }
    }
}
