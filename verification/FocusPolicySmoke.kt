package com.titan.optics
fun main() {
    val large = FocusCandidate(1, .05f, .05f, .95f, .95f)
    val toy = FocusCandidate(2, .55f, .45f, .78f, .72f)
    check(SmartFocusPolicy.select(listOf(large, toy), null, .65f to .58f)?.trackingId == 2)
    val tracked = FocusCandidate(8, .50f, .35f, .78f, .75f)
    val distractor = FocusCandidate(9, .05f, .05f, .40f, .45f)
    check(SmartFocusPolicy.select(listOf(distractor, tracked), 8, .20f to .20f)?.trackingId == 8)
    val previous = FocusCandidate(null, .20f, .20f, .48f, .58f)
    val continuation = FocusCandidate(null, .22f, .21f, .50f, .59f)
    val bigger = FocusCandidate(null, .02f, .02f, .90f, .92f)
    check(SmartFocusPolicy.select(listOf(bigger, continuation), null, null, previous) == continuation)
    check(SmartFocusPolicy.select(listOf(FocusCandidate(3,.05f,.1f,.22f,.3f)), null, .85f to .8f) == null)
    println("SmartFocusPolicy smoke tests: 4 passed")
}
