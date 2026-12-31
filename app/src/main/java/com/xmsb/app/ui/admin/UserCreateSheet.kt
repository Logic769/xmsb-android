package com.xmsb.app.ui.admin

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.xmsb.app.databinding.SheetAdminUserCreateBinding

/**
 * 新增账号底部表单（M6 第二批）。
 * - 固定标题栏 + ScrollView(0dp weight=1) 表单 + 固定底部「取消 / 创建」；
 * - BottomSheetDialog 在 setOnShowListener 里用 FrameLayout.LayoutParams 设定高度（避免 MarginLayoutParams 强转崩溃）；
 * - 软键盘：窗口 adjustResize + IME insets 兜底抬升底部按钮；
 * - 字段：username / display_name / department / role(普通用户/管理员) / 可选初始密码；
 * - 保存中禁用按钮；校验/请求错误显示在表单内且不关闭；成功由 Fragment 收事件后 dismiss。
 */
internal class UserCreateSheet(
    context: Context,
    private val onSubmit: (AdminUserForm) -> String?,
    private val onDismissed: (UserCreateSheet) -> Unit,
) {
    private val binding: SheetAdminUserCreateBinding =
        SheetAdminUserCreateBinding.inflate(LayoutInflater.from(context))
    private val dialog = BottomSheetDialog(context)
    private var saving = false

    init {
        binding.tvSheetTitle.text = "新增账号"

        dialog.setContentView(binding.root)
        val screenHeight = context.resources.displayMetrics.heightPixels
        dialog.behavior.peekHeight = (screenHeight * 0.9f).toInt()
        dialog.behavior.skipCollapsed = true
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener {
            // 必须用 MarginLayoutParams 子类（FrameLayout.LayoutParams）：BottomSheet 容器测量会强转 MarginLayoutParams，
            // 传普通 ViewGroup.LayoutParams 会 ClassCastException 崩溃
            binding.root.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (screenHeight * 0.9f).toInt(),
            )
            dialog.behavior.isDraggable = false
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            @Suppress("DEPRECATION")
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            ViewCompat.requestApplyInsets(binding.root)
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.updatePadding(bottom = if (imeVisible) imeBottom else 0)
            insets
        }
        dialog.setOnDismissListener {
            binding.tvFormError.text = ""
            // 关闭/成功后清理密码框，避免敏感输入残留在已销毁的表单视图/内存里
            clearSensitive()
            onDismissed(this)
        }

        binding.ivClose.setOnClickListener { if (!saving) dialog.dismiss() }
        binding.btnCancel.setOnClickListener { if (!saving) dialog.dismiss() }
        binding.btnSubmit.setOnClickListener {
            if (saving) return@setOnClickListener
            hideIme()
            binding.tvFormError.visibility = View.GONE
            binding.tvFormError.text = ""
            val error = onSubmit(readForm())
            if (error != null) {
                showError(error)
            } else {
                setSaving(true)
            }
        }
    }

    fun show() {
        dialog.show()
    }

    val isShowing: Boolean get() = dialog.isShowing

    fun dismiss() {
        dialog.dismiss()
    }

    /** 创建中：禁用创建/取消/关闭按钮并显示「创建中…」；禁止返回键关闭，避免请求途中丢表单。 */
    fun setSaving(value: Boolean) {
        saving = value
        binding.btnSubmit.isEnabled = !value
        binding.btnCancel.isEnabled = !value
        binding.ivClose.isEnabled = !value
        binding.btnSubmit.alpha = if (value) 0.55f else 1f
        binding.btnCancel.alpha = if (value) 0.55f else 1f
        binding.ivClose.alpha = if (value) 0.55f else 1f
        binding.btnSubmit.text = if (value) "创建中…" else "创建"
        dialog.setCancelable(!value)
    }

    /** 错误显示在表单内（不关闭表单）：同步校验错误与请求失败都走这里。 */
    fun showError(message: String) {
        setSaving(false)
        // 提交失败后不保留密码明文，用户重试需重新输入
        clearSensitive()
        binding.tvFormError.text = message
        binding.tvFormError.visibility = View.VISIBLE
    }

    /** 清理敏感输入（初始密码）。 */
    fun clearSensitive() {
        if (binding.etPassword.text?.isNotEmpty() == true) binding.etPassword.setText("")
    }

    private fun readForm(): AdminUserForm = AdminUserForm(
        username = binding.etUsername.text?.toString().orEmpty(),
        displayName = binding.etDisplayName.text?.toString().orEmpty(),
        department = binding.etDepartment.text?.toString().orEmpty(),
        role = if (binding.rbRoleAdmin.isChecked) AdminWriteRules.ROLE_ADMIN else AdminWriteRules.ROLE_USER,
        password = binding.etPassword.text?.toString().orEmpty(),
    )

    private fun hideIme() {
        val imm = binding.root.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }
}
