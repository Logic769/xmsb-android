package com.xmsb.app.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class LoginViewModel(
    private val repo: AuthRepository,
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val checkingSession: Boolean = false,
        val loading: Boolean = false,
        val error: String? = null,
        val errorPhase: UiPhase? = null,
        val success: Boolean = false,
        val mustChangePassword: Boolean = false,
        val adminMode: Boolean = false,
        val adminLogin: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** 登录/恢复会话请求代数：登出、切换模式或新请求后，迟到响应一律丢弃。 */
    private var authSeq = 0
    private var loginJob: Job? = null

    /** 启动时如本地有 token + 用户快照：立即进入主壳，/me 由 MainActivity 后台复核；无快照才走原阻塞校验。 */
    fun resume() {
        if (!repo.isLoggedIn) return
        loginJob?.cancel()
        loginJob = null
        val seq = ++authSeq
        val cached = repo.currentUser()
        if (cached != null) {
            _state.update {
                it.copy(
                    checkingSession = false,
                    loading = false,
                    success = true,
                    error = null,
                    errorPhase = null,
                    mustChangePassword = cached.mustChangePassword,
                    adminLogin = false,
                )
            }
            return
        }
        scope().launch {
            _state.update { it.copy(checkingSession = true, loading = false, error = null, errorPhase = null) }
            repo.resumeSession().fold(
                onSuccess = { user ->
                    if (seq != authSeq) return@fold
                    _state.update {
                        it.copy(
                            checkingSession = false,
                            success = true,
                            mustChangePassword = user.mustChangePassword,
                            adminLogin = false,
                        )
                    }
                },
                onFailure = {
                    if (seq != authSeq) return@fold
                    _state.update { it.copy(checkingSession = false) }
                },
            )
        }
    }

    fun setAdminMode(adminMode: Boolean) {
        val cur = _state.value
        if (cur.loading || cur.checkingSession) return
        // 切换登录入口作废任何在上一个入口发起的迟到响应
        authSeq++
        loginJob?.cancel()
        loginJob = null
        _state.update { it.copy(adminMode = adminMode, error = null, errorPhase = null, success = false) }
    }

    fun login(username: String, password: String, adminMode: Boolean) {
        if (username.isBlank() || password.isEmpty()) {
            _state.update { it.copy(error = "请输入用户名和密码", errorPhase = UiPhase.ERROR) }
            return
        }
        // 会话恢复/校验期间与禁用登录按钮保持一致：忽略键盘完成键等绕过禁用态的提交
        if (_state.value.loading || _state.value.checkingSession) return
        loginJob?.cancel()
        val seq = ++authSeq
        loginJob = scope().launch {
            _state.update { it.copy(loading = true, error = null, errorPhase = null, adminMode = adminMode) }
            repo.login(username, password).fold(
                onSuccess = { user ->
                    if (seq != authSeq) return@fold
                    val isAdmin = user.isAdminRole
                    if (adminMode != isAdmin) {
                        // 与网页端一致：入口与账号角色不匹配时立即登出并提示
                        repo.logout()
                        _state.update {
                            it.copy(
                                loading = false,
                                success = false,
                                mustChangePassword = false,
                                adminLogin = false,
                                errorPhase = UiPhase.ERROR,
                                error = if (adminMode) {
                                    "该账号没有管理员权限，请使用管理员账号登录"
                                } else {
                                    "该账号为管理员，请点击『管理员登录』后登录"
                                },
                            )
                        }
                    } else {
                        _state.update {
                            it.copy(
                                loading = false,
                                success = true,
                                mustChangePassword = user.mustChangePassword,
                                adminLogin = adminMode,
                            )
                        }
                    }
                },
                onFailure = { e ->
                    if (seq != authSeq) return@fold
                    _state.update {
                        it.copy(
                            loading = false,
                            error = UiCopy.errorText(e, "登录失败，请稍后重试"),
                            errorPhase = UiCopy.phaseOf(e) ?: UiPhase.ERROR,
                        )
                    }
                },
            )
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { LoginViewModel(container.authRepository) }
        }
    }
}
