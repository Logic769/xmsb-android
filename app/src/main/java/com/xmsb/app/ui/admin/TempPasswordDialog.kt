package com.xmsb.app.ui.admin

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.content.DialogInterface
import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.xmsb.app.databinding.DialogAdminTempPasswordBinding

/**
 * 一次性「临时密码（仅显示一次）」弹窗（M6 第二批）：
 * - 等宽可选文本 + 复制按钮（复制后仅在弹窗内提示已复制）；
 * - FLAG_SECURE 防截屏/录屏/最近任务预览；点击外部与返回键均不可关闭，只能点「我已保存」；
 * - 密码只在内存里，不写 Prefs、不 log、不放 Toast、不入 SavedState；关闭/销毁时清空文案与引用。
 */
internal class TempPasswordDialog(
    context: Context,
    username: String,
    password: String,
    fromCreate: Boolean,
    private val onDismissed: (TempPasswordDialog) -> Unit,
) {
    private val binding: DialogAdminTempPasswordBinding =
        DialogAdminTempPasswordBinding.inflate(LayoutInflater.from(context))
    private val dialog = androidx.appcompat.app.AlertDialog.Builder(context)
        .setTitle("临时密码（仅显示一次）")
        .setView(binding.root)
        .setPositiveButton("我已保存", null)
        .create()
    private var secretCleared = false
    private val previousFocus: View? = (context as? Activity)?.currentFocus

    init {
        val account = username.trim()
        binding.tvTempAccount.text = if (account.isEmpty()) "" else "账号：$account"
        binding.tvTempAccount.visibility = if (account.isEmpty()) View.GONE else View.VISIBLE
        binding.tvTempPassword.text = password
        binding.tvTempHint.text = if (fromCreate) {
            "请立即复制并妥善保管，关闭后将无法再次查看。该账号首次登录须修改密码；新账号可能排在列表后页，可在列表中搜索用户名查看。"
        } else {
            "请立即复制并妥善保管，关闭后将无法再次查看。该账号首次登录须修改密码。"
        }
        binding.btnCopy.setOnClickListener {
            if (copySecret(context, binding.tvTempPassword.text?.toString().orEmpty())) {
                binding.tvTempCopyState.visibility = View.VISIBLE
            }
        }
        // 点击外部/返回键不可关闭，必须点「我已保存」
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        // 禁止截屏 / 录屏 / 最近任务预览里泄露密码
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            // 明确初始焦点落在「我已保存」主按钮，便于键盘/TalkBack 用户确认关闭
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.requestFocus()
        }
        dialog.setOnDismissListener {
            clearSecret()
            previousFocus?.takeIf { it.isAttachedToWindow }?.requestFocus()
            onDismissed(this)
        }
    }

    fun show() {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    /** 关闭并清掉内存中的密码文案（Fragment onDestroyView 兜底）。 */
    fun dismissAndClear() {
        clearSecret()
        dialog.dismiss()
    }

    private fun clearSecret() {
        if (secretCleared) return
        secretCleared = true
        binding.tvTempPassword.setTextIsSelectable(false)
        binding.tvTempPassword.text = ""
        binding.tvTempCopyState.visibility = View.GONE
    }

    private fun copySecret(context: Context, value: String): Boolean {
        if (value.isEmpty()) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText("临时密码", value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+：标记为敏感内容，避免系统剪贴板预览直接展示密码
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        return runCatching { clipboard.setPrimaryClip(clip) }.isSuccess
    }
}
