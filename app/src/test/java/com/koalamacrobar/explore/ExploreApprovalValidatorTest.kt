package com.koalamacrobar.explore

import org.junit.Assert.assertTrue
import org.junit.Test

class ExploreApprovalValidatorTest {
    private val now = 1_800_000_000_000L
    private fun approval(
        task: String = "open Koala",
        nonce: String = "abc123",
        issued: Long = now - 1_000L,
        expires: Long = now + 5 * 60_000L
    ) = ExploreApproval(task, nonce, issued, expires)

    private fun validate(
        a: ExploreApproval? = approval(),
        lastSeen: String? = null,
        enabled: Boolean = true,
        running: Boolean = false
    ) = ExploreApprovalValidator.validate(a, now, lastSeen, enabled, running)

    @Test fun acceptsFreshApproval() {
        assertTrue(validate() is ExploreApprovalDecision.Accept)
    }

    @Test fun rejectsExpired() {
        assertTrue(validate(approval(expires = now - 1)) is ExploreApprovalDecision.Reject)
    }

    @Test fun rejectsReusedNonce() {
        assertTrue(validate(lastSeen = "abc123") is ExploreApprovalDecision.Reject)
    }

    @Test fun rejectsWhenDisabled() {
        assertTrue(validate(enabled = false) is ExploreApprovalDecision.Reject)
    }

    @Test fun rejectsWhenAlreadyRunning() {
        assertTrue(validate(running = true) is ExploreApprovalDecision.Reject)
    }

    @Test fun rejectsLongValidityWindow() {
        val a = approval(issued = now, expires = now + 60 * 60_000L)
        assertTrue(validate(a) is ExploreApprovalDecision.Reject)
    }

    @Test fun rejectsBlankTaskAndNonce() {
        assertTrue(validate(approval(task = " ")) is ExploreApprovalDecision.Reject)
        assertTrue(validate(approval(nonce = "")) is ExploreApprovalDecision.Reject)
    }

    @Test fun parseRoundTrip() {
        val json = """{"task":"tap LOAD","nonce":"n1","issued_at_epoch_ms":$now,"expires_at_epoch_ms":${now + 1000}}"""
        val parsed = ExploreApprovalValidator.parse(json)
        assertTrue(parsed?.task == "tap LOAD" && parsed.nonce == "n1")
        assertTrue(ExploreApprovalValidator.parse("not json") == null)
    }
}
