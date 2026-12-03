package com.grainbeaute.samlab

internal object InteriorPoint {
    data class Region(val point: Int, val pixels: BooleanArray)

    /** Cherche un point éloigné du bord dans la plus grande composante à huit voisins. */
    fun find(mask: BooleanArray, width: Int, height: Int): Region? {
        val labels = IntArray(mask.size)
        val queue = IntArray(mask.size)
        var label = 0
        var largest = 0
        var largestSize = 0
        for (start in mask.indices) {
            if (!mask[start] || labels[start] != 0) continue
            label++
            labels[start] = label
            queue[0] = start
            var read = 0
            var size = 1
            while (read < size) {
                val pixel = queue[read++]
                val x = pixel % width
                val y = pixel / width
                for (ny in maxOf(0, y - 1)..minOf(height - 1, y + 1)) {
                    for (nx in maxOf(0, x - 1)..minOf(width - 1, x + 1)) {
                        val next = ny * width + nx
                        if (!mask[next] || labels[next] != 0) continue
                        labels[next] = label
                        queue[size++] = next
                    }
                }
            }
            if (size > largestSize) {
                largest = label
                largestSize = size
            }
        }
        if (largest == 0) return null
        val region = BooleanArray(mask.size) { labels[it] == largest }

        // Bord de fond autour de l’image, puis deux passes de distance de chanfrein.
        val stride = width + 2
        val distance = IntArray(stride * (height + 2))
        for (y in 1..height) for (x in 1..width) {
            val pixel = (y - 1) * width + x - 1
            if (!region[pixel]) continue
            val i = y * stride + x
            distance[i] = minOf(
                minOf(distance[i - 1], distance[i - stride]) + 10,
                minOf(distance[i - stride - 1], distance[i - stride + 1]) + 14
            )
        }
        var best = 0
        var point: Int? = null
        for (y in height downTo 1) for (x in width downTo 1) {
            val i = y * stride + x
            if (distance[i] == 0) continue
            distance[i] = minOf(
                distance[i], minOf(distance[i + 1], distance[i + stride]) + 10,
                minOf(distance[i + stride - 1], distance[i + stride + 1]) + 14
            )
            if (distance[i] > best) {
                best = distance[i]
                point = (y - 1) * width + x - 1
            }
        }
        return point?.let { Region(it, region) }
    }
}
