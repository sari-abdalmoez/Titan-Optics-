package com.titan.optics

fun main() {
    val output = Dim(1920, 1080)
    val s720 = Dim(1280, 720)
    val s1080 = Dim(1920, 1080)
    val s1440 = Dim(2560, 1440)
    val s4k = Dim(3840, 2160)
    check(Selection.videoPreviewInputSize(
        listOf(s720, s1080, s1440, s4k), output, 30,
        mapOf(s720 to 60, s1080 to 60, s1440 to 30, s4k to 15)
    ) == s1440)
    check(Selection.videoPreviewInputSize(
        listOf(s1080, s1440), output, 60, mapOf(s1080 to 30)
    ) == null)
    check(Selection.videoPreviewInputSize(
        listOf(s1080), output, 30, emptyMap()
    ) == null)
    println("Selection smoke tests: 3 passed")
}
