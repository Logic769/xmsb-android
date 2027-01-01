package com.xmsb.app.ui.admin

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.R
import com.xmsb.app.data.model.User
import com.xmsb.app.databinding.ItemAdminUserBinding
import com.xmsb.app.util.formatLocalDateTime
import java.util.Locale

/**
 * 账号卡片列表适配器（M6 第二批）：卡片操作「切换角色 / 启用停用 / 重置密码」。
 * - 当前登录管理员自己的卡片隐藏「重置密码」（管理员不能重置自己的密码）；
 * - 写入中禁用该卡片操作并显示处理中，仅重绑对应忙碌行。
 */
class AdminUsersAdapter(
    private val selfUserId: Int,
    private val onRole: (User) -> Unit,
    private val onToggleStatus: (User) -> Unit,
    private val onResetPassword: (User) -> Unit,
) : ListAdapter<AdminUsersAdapter.Row, AdminUsersAdapter.VH>(DIFF) {

    data class Row(val user: User, val busy: Boolean, val readOnly: Boolean = false)

    fun submit(list: List<User>, inFlightKeys: Set<String> = emptySet(), readOnly: Boolean = false) {
        submitList(list.map { user ->
            val busy = inFlightKeys.any {
                it == AdminUsersViewModel.roleKey(user.id) ||
                    it == AdminUsersViewModel.statusKey(user.id) ||
                    it == AdminUsersViewModel.resetKey(user.id)
            }
            Row(user, busy, readOnly)
        })
    }

    class VH(val b: ItemAdminUserBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAdminUserBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = getItem(position)
        val item = row.user
        val busy = row.busy
        val readOnly = row.readOnly
        val b = holder.b
        val ctx = b.root.context
        val username = item.username.ifBlank { "未命名账号" }
        val displayName = item.displayName.takeIf { it.isNotBlank() } ?: username
        val department = item.department?.takeIf { it.isNotBlank() } ?: "未填写部门"
        b.tvUsername.text = username
        b.tvDisplayName.text = displayName
        b.tvDepartment.text = "部门：$department"
        b.tvRole.text = AdminText.roleLabel(item.role)
        b.tvStatus.text = AdminText.statusLabel(item.status)
        val active = item.status.trim().lowercase(Locale.ROOT) == "active"
        b.tvStatus.setTextColor(ContextCompat.getColor(ctx, if (active) R.color.score_high else R.color.desc_text))
        val lastLogin = item.lastLoginAt?.trim().orEmpty()
        b.tvLastLogin.text = if (lastLogin.isEmpty()) {
            "最近登录：暂无登录记录"
        } else {
            "最近登录：${formatLocalDateTime(lastLogin)}"
        }

        val isSelf = item.id != 0 && item.id == selfUserId
        b.tvSelfTag.visibility = if (isSelf) View.VISIBLE else View.GONE

        b.tvUserBusy.visibility = if (busy) View.VISIBLE else View.INVISIBLE
        b.tvUserStatusAction.text = if (active) "禁用" else "启用"
        b.tvUserResetAction.visibility = if (isSelf) View.GONE else View.VISIBLE
        val actionsEnabled = !busy && !readOnly
        setActionEnabled(b.tvUserRoleAction, actionsEnabled)
        setActionEnabled(b.tvUserStatusAction, actionsEnabled)
        setActionEnabled(b.tvUserResetAction, actionsEnabled && !isSelf)
        b.tvUserRoleAction.setOnClickListener { if (actionsEnabled) onRole(item) }
        b.tvUserStatusAction.setOnClickListener { if (actionsEnabled) onToggleStatus(item) }
        b.tvUserResetAction.setOnClickListener { if (actionsEnabled && !isSelf) onResetPassword(item) }
    }

    private fun setActionEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
        view.alpha = if (enabled) 1f else 0.4f
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                identity(oldItem.user) == identity(newItem.user)

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = oldItem == newItem

            private fun identity(user: User): String =
                if (user.id != 0) "id:${user.id}" else listOf(user.username, user.createdAt.orEmpty()).joinToString("|")
        }
    }
}
