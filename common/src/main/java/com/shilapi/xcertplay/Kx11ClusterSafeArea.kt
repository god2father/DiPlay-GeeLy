package com.shilapi.xcertplay

import android.graphics.RectF

/**
 * 1920x720 physical safe-area coordinates for the 2025 Geely Xingyue L (KX11_A2) Display 4
 * instrument cluster, calibrated against QNX permanent hardware overlays (Document Section 4.1).
 *
 * All coordinates are expressed in native Display 4 pixels (`1920 x 720`, 320 dpi).
 */
internal object Kx11ClusterSafeArea {
    const val WIDTH = 1920f
    const val HEIGHT = 720f

    // QNX permanent hardware overlays (strictly no Android text or icons inside top/bottom bands)
    val TOP_BANNER = RectF(0f, 0f, 1920f, 135f)
    val BOTTOM_BANNER = RectF(0f, 615f, 1920f, 720f)
    val CENTER_ADAS_STAGE = RectF(680f, 135f, 1240f, 615f)

    // Android unobstructed wing regions
    val LEFT_WING_GOLD = RectF(48f, 150f, 640f, 590f)
    val RIGHT_WING_TOP_TBT = RectF(1280f, 135f, 1872f, 370f)
    val RIGHT_WING_BOTTOM_STABLE = RectF(1280f, 385f, 1872f, 595f)

    // Full-map mode edge scrims & TBT card backing
    const val MAP_TOP_SCRIM_BOTTOM = 150f
    const val MAP_BOTTOM_SCRIM_TOP = 575f
    val MAP_TBT_BACKING = RectF(1320f, 125f, 1900f, 375f)
}
