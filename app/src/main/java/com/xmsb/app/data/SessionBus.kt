package com.xmsb.app.data

import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * 全局会话事件：网络层收到 401（非登录/改密接口）时清会话并发出一个信号，
 * 主壳 MainActivity 监听后回到登录页。登录页自己不用监听（它已在登录页）。
 */
object SessionBus {
    val expired = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
}
