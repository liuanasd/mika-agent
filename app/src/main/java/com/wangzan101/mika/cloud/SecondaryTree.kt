package com.wangzan101.mika.cloud

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary

/** Strictly local mirror admission. Never serialize a text, node or intermediate tree. */
internal object SecondaryTree {
    enum class Verdict { PUBLIC, UNKNOWN, PROTECTED }
    // Ordinary search fields are inspectable. Password inputs are held separately.
    // Embedded surfaces stay UNKNOWN because their inner tree is not independently public.
    private val opaque = Regex("WebView|SurfaceView|TextureView|ComposeView|VideoView", RegexOption.IGNORE_CASE)

    /** Align with the main-display inspect rule: a Settings menu row that merely
     * names 密码/指纹 is not a credential page. Hold only challenges, password
     * fields, or a sparse/focused/editable credential surface. */
    fun holdsSensitiveSurface(
        challenge: Boolean,
        sensitive: Boolean,
        editable: Boolean,
        focused: Boolean,
        password: Boolean,
        nodeCount: Int,
    ): Boolean = challenge || password || (sensitive && (editable || focused || nodeCount < 10))

    fun inspect(root: AccessibilityNodeInfo, window: Int, pkg: String): Verdict {
        var count = 0
        var opaqueArea = false
        var visibleLabels = 0
        var sensitiveSeen = false
        fun visit(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (++count > 240 || depth > 26 || node.windowId != window ||
                node.packageName?.toString() != pkg || node.childCount > 120) {
                opaqueArea = true
                return false
            }
            val kind = node.inputType and InputType.TYPE_MASK_CLASS
            val variation = node.inputType and InputType.TYPE_MASK_VARIATION
            val passwordField = node.isPassword ||
                kind == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD ||
                kind == InputType.TYPE_CLASS_TEXT && variation in setOf(
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                )
            if (passwordField || DevPrivacyFence.protectedNode(node)) return true
            val resource = node.viewIdResourceName.orEmpty()
            val hidden = PlanPrivacy.hiddenId(resource)
            if (hidden) sensitiveSeen = true
            if (holdsSensitiveSurface(
                    challenge = false,
                    sensitive = hidden,
                    editable = node.isEditable,
                    focused = node.isFocused,
                    password = false,
                    nodeCount = Int.MAX_VALUE,
                )
            ) return true
            if (opaque.containsMatchIn(node.className?.toString().orEmpty())) opaqueArea = true
            for (text in listOfNotNull(node.text, node.contentDescription, node.hintText, node.paneTitle)) {
                if (text.length > 320) { opaqueArea = true; continue }
                val label = text.toString()
                val challenge = !com.wangzan101.mika.settings.SafetyPreferences.current().allowS1 && GeneralExploreBoundary.isChallenge(label)
                val sensitive = PlanPrivacy.protected(label)
                if (sensitive) sensitiveSeen = true
                if (holdsSensitiveSurface(
                        challenge = challenge,
                        sensitive = sensitive,
                        editable = node.isEditable,
                        focused = node.isFocused,
                        password = passwordField,
                        nodeCount = Int.MAX_VALUE,
                    )
                ) return true
                if (!PlanPrivacy.safeLabel(label)) opaqueArea = true
                if (node.isVisibleToUser && label.isNotBlank()) visibleLabels++
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index)
                if (child == null) opaqueArea = true else if (visit(child, depth + 1)) return true
            }
            return false
        }
        val blocked = visit(root, 0)
        return when {
            blocked || holdsSensitiveSurface(
                challenge = false,
                sensitive = sensitiveSeen,
                editable = false,
                focused = false,
                password = false,
                nodeCount = count,
            ) -> Verdict.PROTECTED
            opaqueArea || visibleLabels == 0 -> Verdict.UNKNOWN
            else -> Verdict.PUBLIC
        }
    }
}
