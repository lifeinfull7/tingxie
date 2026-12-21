package com.local.pureime.security

import android.text.InputType
import android.view.inputmethod.EditorInfo

object SensitiveDetector {

    val DEFAULT_SENSITIVE_PACKAGES: Set<String> = linkedSetOf(
        "com.eg.android.AlipayGphone", // 支付宝
        "com.unionpay",                // 云闪付
        "com.icbc",                    // 工商银行
        "com.chinamworld.main",        // 建设银行
        "com.android.bankabc",         // 农业银行
        "com.chinamworld.bocmbci",     // 中国银行
        "cmb.pb",                      // 招商银行
        "com.bankcomm.Bankcomm",       // 交通银行
        "com.yitong.mbank.psbc",       // 邮储银行
        "com.pingan.paces.ccms"        // 平安口袋银行
    )

    /**
     * isPassword: 仅密码框/PIN框为 true -> 强制直出字符，禁用拼音组合
     * isSensitive: 密码框/无痕模式/银行黑名单均为 true -> 禁语音、禁个人词频学习、禁历史记忆，但非密码框仍可正常离线打中文
     */
    data class DetectionResult(
        val isSensitive: Boolean,
        val isPassword: Boolean,
        val reason: String
    )

    fun evaluate(info: EditorInfo?, blacklist: Set<String>): DetectionResult {
        if (info == null) return DetectionResult(false, false, "")

        val typeClass = info.inputType and InputType.TYPE_MASK_CLASS
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION

        val isPassword = when (typeClass) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        if (isPassword) {
            return DetectionResult(isSensitive = true, isPassword = true, reason = "密码框")
        }

        val isIncognito = (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        if (isIncognito) {
            return DetectionResult(isSensitive = true, isPassword = false, reason = "无痕模式")
        }

        val pkg = info.packageName.orEmpty()
        if (pkg.isNotEmpty() && pkg in blacklist) {
            return DetectionResult(isSensitive = true, isPassword = false, reason = "敏感应用")
        }

        return DetectionResult(false, false, "")
    }
}
