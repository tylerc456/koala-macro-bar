package com.koalamacrobar.explore

import org.json.JSONObject

/**
 * Chat-approved Explore start (Tyler, Dec 23 2026).
 *
 * Tyler prompts Mark in Muse chat; Mark shows an approval card; on tap,
 * Mark writes `explore-approval.json` into the Agent Bridge `explore`
 * folder. Macro Bar polls for it and starts one Explore session.
 *
 * Safety: approval is single-use (nonce), short-lived (expiry), and
 * task-scoped. STOP banner/button always ends the session.
 */
data class ExploreApproval(
    val task: String,
    val nonce: String,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long
)

sealed interface ExploreApprovalDecision {
    data class Accept(val approval: ExploreApproval) : ExploreApprovalDecision
    data class Reject(val reason: String) : ExploreApprovalDecision
}

object ExploreApprovalValidator {
    const val FILE_NAME = "explore-approval.json"
    const val MAX_VALIDITY_MS = 10L * 60L * 1000L
    const val CLOCK_SKEW_MS = 60L * 1000L

    fun parse(json: String): ExploreApproval? = runCatching {
        val obj = JSONObject(json)
        ExploreApproval(
            task = obj.optString("task").trim(),
            nonce = obj.optString("nonce").trim(),
            issuedAtEpochMs = obj.optLong("issued_at_epoch_ms", -1L),
            expiresAtEpochMs = obj.optLong("expires_at_epoch_ms", -1L)
        )
    }.getOrNull()

    fun validate(
        approval: ExploreApproval?,
        nowEpochMs: Long,
        lastSeenNonce: String?,
        enabled: Boolean,
        exploreAlreadyRunning: Boolean
    ): ExploreApprovalDecision {
        if (!enabled) return ExploreApprovalDecision.Reject("approval polling disabled")
        if (approval == null) return ExploreApprovalDecision.Reject("unparseable approval")
        if (approval.task.isBlank()) return ExploreApprovalDecision.Reject("missing task")
        if (approval.nonce.isBlank()) return ExploreApprovalDecision.Reject("missing nonce")
        if (approval.nonce == lastSeenNonce) {
            return ExploreApprovalDecision.Reject("nonce already used")
        }
        if (approval.issuedAtEpochMs <= 0L || approval.expiresAtEpochMs <= 0L) {
            return ExploreApprovalDecision.Reject("missing timestamps")
        }
        if (approval.expiresAtEpochMs - approval.issuedAtEpochMs > MAX_VALIDITY_MS) {
            return ExploreApprovalDecision.Reject("validity window too long")
        }
        if (nowEpochMs > approval.expiresAtEpochMs) {
            return ExploreApprovalDecision.Reject("approval expired")
        }
        if (approval.issuedAtEpochMs > nowEpochMs + CLOCK_SKEW_MS) {
            return ExploreApprovalDecision.Reject("approval issued in future")
        }
        if (exploreAlreadyRunning) {
            return ExploreApprovalDecision.Reject("explore already running")
        }
        return ExploreApprovalDecision.Accept(approval)
    }
}
