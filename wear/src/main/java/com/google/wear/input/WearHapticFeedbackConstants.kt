package com.google.wear.input

import android.view.HapticFeedbackConstants

/**
 * 某些手表声明 FEATURE_WATCH 且 API 34+，但没有预装 Google Wear Input，
 * Wear Compose 会直接引用该类并触发 NoClassDefFoundError。
 * 系统类存在时由 boot classpath 优先加载，这里只在缺失时提供标准触觉常量兜底。
 */
object WearHapticFeedbackConstants {
    @JvmStatic
    fun getScrollItemFocus(): Int = HapticFeedbackConstants.VIRTUAL_KEY

    @JvmStatic
    fun getScrollTick(): Int = HapticFeedbackConstants.CLOCK_TICK

    @JvmStatic
    fun getScrollLimit(): Int = HapticFeedbackConstants.KEYBOARD_TAP
}
