package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** auth 与 me 接口返回的 public_user（KDoc 里不要出现斜杠星号，Kotlin 块注释可嵌套）。 */
@Serializable
data class User(
    val id: Int = 0,
    val username: String = "",
    @SerialName("display_name") val displayName: String = "",
    val department: String? = null,
    val role: String = "",
    val status: String = "",
    @SerialName("must_change_password") val mustChangePassword: Boolean = false,
    @SerialName("last_login_at") val lastLoginAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("is_admin") val isAdmin: Boolean = false,
) {
    val isAdminRole: Boolean get() = isAdmin || role == "admin"
}
