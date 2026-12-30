package com.xmsb.app.ui.login

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.databinding.ActivityLoginBinding
import com.xmsb.app.ui.admin.AdminActivity
import com.xmsb.app.ui.main.MainActivity
import kotlinx.coroutines.launch

/**
 * 登录页：版式照 IT之家 activity_login（白底、30dp 左右边距、50dp 浅灰圆角输入块、红底 50dp 主按钮）。
 * 业务逻辑保持 M1：登录 / 恢复会话 / 临时密码跳「我的」tab。
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private var navigated: Boolean = false

    private val viewModel: LoginViewModel by viewModels {
        LoginViewModel.factory((application as App).container)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.ivBack.setOnClickListener { finish() }
        binding.btnLogin.setOnClickListener {
            viewModel.login(
                binding.etUsername.text?.toString().orEmpty(),
                binding.etPassword.text?.toString().orEmpty(),
                viewModel.state.value.adminMode,
            )
        }
        binding.tvModeSwitch.setOnClickListener {
            val cur = viewModel.state.value
            if (cur.loading || cur.checkingSession) return@setOnClickListener
            viewModel.setAdminMode(!cur.adminMode)
            binding.etPassword.setText("")
        }
        binding.etUsername.doAfterTextChanged { clearError() }
        binding.etPassword.doAfterTextChanged { clearError() }

        binding.etUsername.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                binding.etPassword.requestFocus()
                true
            } else {
                false
            }
        }
        binding.etPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL) {
                binding.btnLogin.performClick()
                true
            } else {
                false
            }
        }
        binding.ibTogglePassword.setOnClickListener { togglePasswordVisibility() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }

        // 只有首次进入才自动恢复会话（旋转屏幕不重复触发）
        if (savedInstanceState == null) viewModel.resume()
    }

    private fun clearError() {
        if (binding.tvError.visibility != View.GONE) {
            binding.tvError.visibility = View.GONE
            binding.tvError.text = ""
        }
    }

    private fun togglePasswordVisibility() {
        val et = binding.etPassword
        val visible = et.inputType ==
            (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        et.inputType = if (visible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        et.setSelection(et.text?.length ?: 0)
        binding.ibTogglePassword.setImageResource(
            if (visible) R.drawable.ic_eye_off else R.drawable.ic_eye_on,
        )
    }

    private fun render(state: LoginViewModel.UiState) {
        val busy = state.loading || state.checkingSession
        binding.btnLogin.isEnabled = !busy
        binding.btnLogin.alpha = if (busy) 0.7f else 1f
        binding.pbLogin.visibility = if (busy) View.VISIBLE else View.GONE
        binding.tvLoginButton.text =
            if (busy) {
                getString(R.string.login_loading)
            } else if (state.adminMode) {
                "登录管理控制台"
            } else {
                getString(R.string.login_button)
            }
        binding.tvTitle.text = if (state.adminMode) "管理员登录" else "账号登录"
        binding.tvSubtitle.text = if (state.adminMode) {
            "请使用管理员账号和密码登录"
        } else {
            "使用管理员分配的账号和密码登录"
        }
        binding.tvModeSwitch.text = if (state.adminMode) "返回普通登录" else "管理员登录"
        binding.tvModeSwitch.isEnabled = !busy
        binding.tvModeSwitch.alpha = if (busy) 0.4f else 1f
        binding.tvError.visibility = if (state.error != null) View.VISIBLE else View.GONE
        binding.tvError.text = state.error.orEmpty()

        if (state.success && !navigated) {
            navigated = true
            if (state.adminLogin && !state.mustChangePassword) {
                startActivity(Intent(this, AdminActivity::class.java))
            } else {
                val tab = if (state.mustChangePassword) MainActivity.TAB_PROFILE else MainActivity.TAB_HOME
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_START_TAB, tab),
                )
            }
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.in_right, R.anim.out_left)
        }
    }
}
