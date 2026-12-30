package com.xmsb.app.util

import android.content.res.Resources
import android.util.TypedValue

fun dp(value: Float): Float = value * Resources.getSystem().displayMetrics.density

fun dpInt(value: Float): Int = dp(value).toInt()

fun sp(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, Resources.getSystem().displayMetrics)
