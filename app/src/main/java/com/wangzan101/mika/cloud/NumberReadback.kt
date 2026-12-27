package com.wangzan101.mika.cloud

/** Match a translated field name only when the answer repeats its exact visible identifier. */
internal object NumberReadback {
    private val request = Regex("""(?i)\b(read|report|show|find|check)\b.*\b(number|identifier|id)\b""")
    private val field = Regex("""(?:编号|序号|识别码|标识符)\s*[:：#]?\s*([0-9]{1,32})(?![0-9A-Za-z])""")
    private val numbers = Regex("""(?<![0-9A-Za-z])[0-9]{1,32}(?![0-9A-Za-z])""")

    fun localized(goal: String?, answer: String, labels: List<String>): List<String> {
        if (goal == null || !request.containsMatchIn(goal)) return labels
        val value = field.findAll(labels.joinToString(" ")).map { it.groupValues[1] }.distinct().singleOrNull() ?: return labels
        if (numbers.findAll(answer).none { it.value == value }) return labels
        return labels + "number identifier id"
    }
}
