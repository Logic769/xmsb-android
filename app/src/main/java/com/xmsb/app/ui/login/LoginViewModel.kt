package com.xmsb.app.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.repo.AuthRepository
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
        val success: Boolean = false,
        val mustChangePassword: Boolean = false,
        val adminMode: Boolean = false,
        val adminLogin: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** 启动时如本地有 token + 用户快照：立即进入主壳，/me 由 MainActivity 后台复核；无快照才走原阻塞校验。 */
    fun resume() {
        if (!repo.isLoggedIn) return
        val cached = repo.currentUser()
        if (cached != null) {
            _state.update {
                it.copy(
                    checkingSession = false,
                    success = true,
                    mustChangePassword = cached.mustChangePassword,
                    adminLogin = false,
                )
            }
            return
        }
        scope().launch {
            _state.update { it.copy(checkingSession = true) }
            repo.resumeSession().fold(
                onSuccess = { user ->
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
                    _state.update { it.copy(checkingSession = false) }
                },
            )
        }
    }

    fun setAdminMode(adminMode: Boolean) {
        val cur = _state.value
        if (cur.loading || cur.checkingSession) return
        _state.update { it.copy(adminMode = adminMode, error = null, success = false) }
    }

    fun login(username: String, password: String, adminMode: Boolean) {
        if (username.isBlank() || password.isEmpty()) {
            _state.update { it.copy(error = "请输入用户名和密码") }
            return
        }
        if (_state.value.loading) return
        scope().launch {
            _state.update { it.copy(loading = true, error = null, adminMode = adminMode) }
            repo.login(username, password).fold(
                onSuccess = { user ->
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
                    _state.update {
                        it.copy(loading = false, error = e.message ?: "登录失败，请稍后重试")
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
