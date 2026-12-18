package com.titan.optics

import org.junit.Assert.*
import org.junit.Test

class SmartFocusPolicyTest {
    @Test fun tapSelectsContainingObjectEvenWhenItIsNotLargest() {
        val large = FocusCandidate(1, 0.05f, 0.05f, 0.95f, 0.95f)
        val toy = FocusCandidate(2, 0.55f, 0.45f, 0.78f, 0.72f)
        assertEquals(2, SmartFocusPolicy.select(listOf(large, toy), null, 0.65f to 0.58f)?.trackingId)
    }

    @Test fun trackedObjectSurvivesProminentDistractor() {
        val tracked = FocusCandidate(8, 0.2f, 0.2f, 0.5f, 0.6f)
        val distractor = FocusCandidate(9, 0.0f, 0.0f, 0.9f, 0.9f)
        assertEquals(8, SmartFocusPolicy.select(listOf(distractor, tracked), 8, null)?.trackingId)
    }

    @Test fun tappedTrackingIdentityFollowsObjectAwayFromOriginalTapPoint() {
        val tracked = FocusCandidate(8, 0.50f, 0.35f, 0.78f, 0.75f)
        val distractor = FocusCandidate(9, 0.05f, 0.05f, 0.40f, 0.45f)
        assertEquals(8, SmartFocusPolicy.select(listOf(distractor, tracked), 8, 0.20f to 0.20f)?.trackingId)
    }

    @Test fun noTapChoosesProminentGenericObject() {
        val small = FocusCandidate(1, 0.1f, 0.1f, 0.22f, 0.25f)
        val large = FocusCandidate(2, 0.3f, 0.2f, 0.75f, 0.8f)
        assertEquals(2, SmartFocusPolicy.select(listOf(small, large), null, null)?.trackingId)
    }

    @Test fun smoothingDampsSmallBoundingBoxJitter() {
        val old = FocusCandidate(1, 0.2f, 0.2f, 0.6f, 0.7f)
        val now = FocusCandidate(1, 0.24f, 0.18f, 0.64f, 0.68f)
        val out = SmartFocusPolicy.smooth(old, now, 0.25f)
        assertEquals(0.21f, out.left, 1e-5f)
        assertEquals(0.195f, out.top, 1e-5f)
    }

    @Test fun previousTargetWinsOverLargerDistractorWhenTrackingIdIsMissing() {
        val previous = FocusCandidate(null, 0.20f, 0.20f, 0.48f, 0.58f)
        val continuation = FocusCandidate(null, 0.22f, 0.21f, 0.50f, 0.59f)
        val distractor = FocusCandidate(null, 0.02f, 0.02f, 0.90f, 0.92f)
        assertEquals(continuation, SmartFocusPolicy.select(listOf(distractor, continuation), null, null, previous))
    }

    @Test fun tapDoesNotJumpToAnUnrelatedDistantObject() {
        val objectAtLeft = FocusCandidate(1, 0.05f, 0.1f, 0.22f, 0.3f)
        assertNull(SmartFocusPolicy.select(listOf(objectAtLeft), null, 0.85f to 0.8f))
    }

    @Test fun tinyAndNearFullFrameDetectionsAreRejected() {
        val tiny = FocusCandidate(1, 0.1f, 0.1f, 0.105f, 0.105f)
        val whole = FocusCandidate(2, 0f, 0f, 1f, 1f)
        assertNull(SmartFocusPolicy.select(listOf(tiny, whole), null, null))
    }
}
