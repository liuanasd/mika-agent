package com.wangzan101.mika.cloud

internal fun needsResultText(eligible: Boolean, obscured: Boolean, empty: Boolean, hasText: Boolean) =
    eligible && !obscured && empty && !hasText

internal fun PlanFrame.needsResultText() =
    needsResultText(visualEligible, obscured, items.isEmpty(), evidenceText.any { it.isNotBlank() })

internal fun PlanFrame.hasResultRegion() = region != null && !needsResultText()
