package com.example.castsender

/** A quality preset. [longSide] caps the longer edge of the captured screen, in pixels. */
data class Quality(val key: String, val label: String, val sub: String, val longSide: Int, val fps: Int, val bps: Int) {
    companion object {
        val ALL = listOf(
            Quality("smooth", "Smooth", "720p · 30 fps · up to 3 Mbps. Easiest on the battery and Wi-Fi.", 1280, 30, 3_000_000),
            Quality("balanced", "Balanced", "1080p · 30 fps · up to 6 Mbps. Good for most things.", 1920, 30, 6_000_000),
            // 2K (2560 px): only when this phone's screen has that many pixels and the receiver can decode it
            Quality("sharp", "Sharp", "1080p, up to 2K when the network, this phone and the receiver allow · up to 16 Mbps.", 2560, 30, 16_000_000),
        )
        fun of(key: String?): Quality = ALL.firstOrNull { it.key == key } ?: ALL[1]
    }
}
