package com.xmsb.app.ui.admin

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.databinding.SheetAdminSiteEditBinding

/**
 * 站点新增/编辑底部表单（M6 第二批）。
 * - 固定标题栏 + ScrollView(0dp weight=1) 表单 + 固定底部「取消 / 保存」；
 * - BottomSheetDialog 在 setOnShowListener 里用 FrameLayout.LayoutParams 设定高度（避免 MarginLayoutParams 强转崩溃）；
 * - 软键盘：窗口 adjustResize + IME insets 兜底抬升底部按钮；
 * - 保存中禁用按钮；校验/请求错误显示在表单内且不关闭；成功由 Fragment 收事件后 dismiss。
 */
internal class SiteEditSheet(
    context: Context,
    private val existing: AdminSite?,
    private val onSave: (AdminSiteForm) -> String?,
    private val onDismissed: (SiteEditSheet) -> Unit,
) {
    private val binding: SheetAdminSiteEditBinding =
        SheetAdminSiteEditBinding.inflate(LayoutInflater.from(context))
    private val dialog = BottomSheetDialog(context)
    private var saving = false

    init {
        val editing = existing != null
        val hasApi = existing?.hasApi == true
        val form = if (existing != null) AdminWriteRules.siteFormOf(existing) else AdminWriteRules.newSiteForm()

        binding.tvSheetTitle.text = if (editing) "编辑站点" else "新增站点"
        binding.etName.setText(form.name)
        binding.etListUrl.setText(form.listUrl)
        binding.etCategory.setText(form.category)
        binding.etRegion.setText(form.region)
        binding.etTimezone.setText(form.timezone)
        binding.etItemXpath.setText(form.itemXpath)
        binding.etTitleXpath.setText(form.titleXpath)
        binding.etUrlXpath.setText(form.urlXpath)
        binding.etDateXpath.setText(form.dateXpath)
        binding.cbRender.isChecked = form.render
        binding.cbEnabled.isChecked = form.enabled

        // 编辑时 name 是 PATCH 路径标识，不可修改
        setFieldEnabled(binding.etName, !editing)
        // 接口型站点：list_url 与 4 个 XPath 由接口配置维护，禁用并显示提示
        binding.tvApiHint.visibility = if (hasApi) View.VISIBLE else View.GONE
        setFieldEnabled(binding.etListUrl, !hasApi)
        setFieldEnabled(binding.etItemXpath, !hasApi)
        setFieldEnabled(binding.etTitleXpath, !hasApi)
        setFieldEnabled(binding.etUrlXpath, !hasApi)
        setFieldEnabled(binding.etDateXpath, !hasApi)
        if (hasApi) {
            binding.etListUrl.hint = "由接口配置维护，不可在此修改"
            binding.etItemXpath.hint = "由接口配置维护"
            binding.etTitleXpath.hint = "由接口配置维护"
            binding.etUrlXpath.hint = "由接口配置维护"
            binding.etDateXpath.hint = "由接口配置维护"
        }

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
            // 键盘：窗口按 adjustResize 处理，并由下方 IME insets 监听兜底抬升底部按钮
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
            onDismissed(this)
        }

        binding.ivClose.setOnClickListener { if (!saving) dialog.dismiss() }
        binding.btnCancel.setOnClickListener { if (!saving) dialog.dismiss() }
        binding.btnSave.setOnClickListener {
            if (saving) return@setOnClickListener
            binding.tvFormError.visibility = View.GONE
            binding.tvFormError.text = ""
            val error = onSave(readForm())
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

    /** 保存中：禁用保存/取消/关闭按钮并显示「保存中…」；同时禁止返回键关闭，避免请求途中丢表单。 */
    fun setSaving(value: Boolean) {
        saving = value
        binding.btnSave.isEnabled = !value
        binding.btnCancel.isEnabled = !value
        binding.ivClose.isEnabled = !value
        binding.btnSave.alpha = if (value) 0.55f else 1f
        binding.btnCancel.alpha = if (value) 0.55f else 1f
        binding.ivClose.alpha = if (value) 0.55f else 1f
        binding.btnSave.text = if (value) "保存中…" else "保存"
        dialog.setCancelable(!value)
    }

    /** 错误显示在表单内（不关闭表单）：同步校验错误与请求失败都走这里。 */
    fun showError(message: String) {
        setSaving(false)
        binding.tvFormError.text = message
        binding.tvFormError.visibility = View.VISIBLE
    }

    private fun readForm(): AdminSiteForm {
        val form = AdminSiteForm(
            name = binding.etName.text?.toString().orEmpty(),
            listUrl = binding.etListUrl.text?.toString().orEmpty(),
            category = binding.etCategory.text?.toString().orEmpty(),
            region = binding.etRegion.text?.toString().orEmpty(),
            timezone = binding.etTimezone.text?.toString().orEmpty(),
            itemXpath = binding.etItemXpath.text?.toString().orEmpty(),
            titleXpath = binding.etTitleXpath.text?.toString().orEmpty(),
            urlXpath = binding.etUrlXpath.text?.toString().orEmpty(),
            dateXpath = binding.etDateXpath.text?.toString().orEmpty(),
            render = binding.cbRender.isChecked,
            enabled = binding.cbEnabled.isChecked,
        )
        // 接口型站点：被禁用的字段不属于本次 PATCH，传空值（仓库层 hasApi=true 时也不会发送它们）
        return if (existing?.hasApi == true) {
            form.copy(
                listUrl = "",
                itemXpath = "",
                titleXpath = "",
                urlXpath = "",
                dateXpath = "",
            )
        } else {
            form
        }
    }

    private fun setFieldEnabled(field: EditText, enabled: Boolean) {
        field.isEnabled = enabled
        field.isFocusable = enabled
        field.isFocusableInTouchMode = enabled
        field.alpha = if (enabled) 1f else 0.55f
    }
}
