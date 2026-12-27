package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cap.phone.SplashAd

/** Local ad / fail-page recognition. Detection only; injection still needs a live lease. */
internal object V2AdReroute {
    private val failPage = Regex("""加载失败|网络异常|出错了|请重试|页面不存在|无法打开|failed to load|try again""", RegexOption.IGNORE_CASE)
    private val retry = Regex("""^(重试|刷新|再试一次|重新加载|retry|reload)$""", RegexOption.IGNORE_CASE)
    private val closeAd = Regex("""^(关闭广告|跳过广告|关闭|skip ad|close ad|close)$""", RegexOption.IGNORE_CASE)
    // Never auto-accept dialogs mentioning credentials, real-name, payments, or OS permissions.
    private val forbiddenAgreeContext = Regex(
        """登录|账号|实名|身份证|密码|验证码|短信|支付|付款|充值|购买|订购|权限|授权|通讯录|位置|相机|录音|电话|login|sign in|password|otp|captcha|payment|permission|authorize""",
        RegexOption.IGNORE_CASE,
    )

    fun skipControl(items: List<PlanControl>): PlanControl? =
        items.firstOrNull { c ->
            val t = c.text.trim()
            !PlanPrivacy.protected(t) &&
                (SplashAd.isSkipText(t) || closeAd.matches(t)) &&
                (c.clickable || c.boundsClickable())
        }

    /** Game first-run consent is a lobby prerequisite, not a credential/permission/payment page.
     * Only the short 同意 button counts, only when 拒绝 is also visible, and NEVER when sensitive
     * auth/payment/permission wording is present on the same screen. */
    fun gamePrivacyAgree(items: List<PlanControl>): PlanControl? {
        if (items.any { forbiddenAgreeContext.containsMatchIn(it.text) || PlanPrivacy.protected(it.text) }) {
            return null
        }
        val agree = items.firstOrNull { it.text.trim() == "同意" && it.bounds1000.size == 4 }
        val decline = items.any { it.text.trim() == "拒绝" }
        return agree?.takeIf { decline }
    }

    fun failRetry(items: List<PlanControl>): PlanControl? {
        val failed = items.any { failPage.containsMatchIn(it.text) }
        if (!failed) return null
        return items.firstOrNull { c ->
            val t = c.text.trim()
            !PlanPrivacy.protected(t) && retry.matches(t) && (c.clickable || c.boundsClickable())
        }
    }

    private fun PlanControl.boundsClickable() = clickable || text.isNotBlank()

    /** Prevents local reroute from looping on the same unresponsive button on the same page. */
    internal class RerouteTracker(private val maxTotal: Int = 3) {
        private val attemptedKeys = mutableSetOf<String>()
        var count: Int = 0
            private set

        fun canAttempt(pkg: String, pageDigest: String, controlText: String): Boolean {
            if (count >= maxTotal) return false
            val key = "$pkg|${pageDigest.take(24)}|${controlText.trim().lowercase()}"
            return key !in attemptedKeys
        }

        fun record(pkg: String, pageDigest: String, controlText: String) {
            val key = "$pkg|${pageDigest.take(24)}|${controlText.trim().lowercase()}"
            attemptedKeys.add(key)
            count++
        }
    }
}
