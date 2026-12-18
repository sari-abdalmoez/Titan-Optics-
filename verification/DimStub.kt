package com.titan.optics

data class Dim(val w: Int, val h: Int) {
    val area: Long get() = w.toLong() * h
    val ratio: Double get() = w.toDouble() / h
    val megapixels: Int get() = Math.round(area / 1_000_000.0).toInt()
}
