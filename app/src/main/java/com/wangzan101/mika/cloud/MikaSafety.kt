package com.wangzan101.mika.cloud

/** Local V2 extension point. Called synchronously. Do not log or retain the request. */
internal enum class ReviewPoint { GOAL, AMENDMENT, ACTION, LOCAL_ACTION }

internal data class ReviewRequest(
    val point: ReviewPoint,
    val goal: String,
    val packageName: String = "",
    val action: String = "",
    val targetLabel: String = "",
)

internal fun interface MikaSafetyReview {
    fun permits(request: ReviewRequest): Boolean
}

internal object MikaSafety {
    // Replace this implementation to supply a policy. No built-in content rules.
    val review = MikaSafetyReview { true }

    fun permits(point: ReviewPoint, goal: String, packageName: String = "",
                action: String = "", targetLabel: String = ""): Boolean =
        review.permits(ReviewRequest(point, goal, packageName, action, targetLabel))
}
