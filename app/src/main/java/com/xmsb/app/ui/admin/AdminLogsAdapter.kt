package com.xmsb.app.ui.admin

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.data.model.OperationLog
import com.xmsb.app.databinding.ItemAdminLogBinding
import com.xmsb.app.util.formatLocalDateTime

/** 操作日志只读卡片列表适配器：本地时间、动作中文（未知回退原 key）、详情最多 3 行。 */
class AdminLogsAdapter : ListAdapter<OperationLog, AdminLogsAdapter.VH>(DIFF) {

    fun submit(list: List<OperationLog>) {
        submitList(list)
    }

    class VH(val b: ItemAdminLogBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAdminLogBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.b
        b.tvLogAction.text = AdminText.actionLabel(item.action)
        b.tvLogTime.text = formatLocalDateTime(item.createdAt)
        b.tvLogUsername.text = item.username.ifBlank { "未知用户" }
        val target = item.target.trim()
        b.tvLogTarget.text = "对象：" + when {
            target.isEmpty() -> "—"
            target.length > 20 -> target.take(18) + "…"
            else -> target
        }
        val detail = item.detail.trim()
        if (detail.isEmpty() || detail == "—") {
            b.tvLogDetail.visibility = android.view.View.GONE
        } else {
            b.tvLogDetail.visibility = android.view.View.VISIBLE
            b.tvLogDetail.text = "详情：$detail"
        }
        b.tvLogIp.text = "IP：${item.ip.ifBlank { "—" }}"
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<OperationLog>() {
            override fun areItemsTheSame(oldItem: OperationLog, newItem: OperationLog): Boolean =
                identity(oldItem) == identity(newItem)

            override fun areContentsTheSame(oldItem: OperationLog, newItem: OperationLog): Boolean =
                oldItem == newItem

            private fun identity(item: OperationLog): String = listOf(
                item.id.toString(),
                item.createdAt,
                item.action,
                item.username,
                item.target,
            ).joinToString("|")
        }
    }
}
