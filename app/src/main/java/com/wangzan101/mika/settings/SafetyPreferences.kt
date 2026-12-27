package com.wangzan101.mika.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Compatibility flags for the deployed V2 protocol. Local review lives in MikaSafety. */
data class SafetyPolicy(
    val allowS1: Boolean = true,
    val allowS2: Boolean = true,
    val allowS3: Boolean = true,
    val antiBanEnabled: Boolean = true,
) {
    val allowAllSensitive: Boolean get() = allowS1 && allowS2 && allowS3

    fun overrideHeaderValue(): String? {
        val parts = buildList {
            if (allowS1) add("s1")
            if (allowS2) add("s2")
            if (allowS3) add("s3")
        }
        return if (parts.isEmpty()) null else parts.joinToString(",")
    }
}

object SafetyPreferences {
    private const val PREFS_NAME = "mika_safety_prefs"
    private const val KEY_ANTI_BAN = "anti_ban_enabled"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val mutable = MutableStateFlow(SafetyPolicy())
    val state: StateFlow<SafetyPolicy> = mutable.asStateFlow()

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        mutable.value = readFrom(sp)
    }

    fun current(): SafetyPolicy = mutable.value

    fun setAntiBanEnabled(context: Context, enabled: Boolean) = update(context) { it.copy(antiBanEnabled = enabled) }

    /** Test-only override helper so unit tests can exercise S1/S2/S3 & anti-ban deterministically. */
    internal fun overrideForTest(policy: SafetyPolicy) {
        prefs = null
        mutable.value = policy
    }

    private fun update(context: Context, transform: (SafetyPolicy) -> SafetyPolicy) {
        val sp = prefs ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { prefs = it }
        val next = transform(mutable.value)
        mutable.value = next
        sp.edit()
            .putBoolean(KEY_ANTI_BAN, next.antiBanEnabled)
            .apply()
    }

    private fun readFrom(sp: SharedPreferences): SafetyPolicy = SafetyPolicy(
        antiBanEnabled = sp.getBoolean(KEY_ANTI_BAN, true),
    )
}
