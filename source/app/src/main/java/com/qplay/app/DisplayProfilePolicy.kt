package com.qplay.app

import java.util.Locale

/**
 * Display recommendations only, adapted from upstream device profiles.
 * No automatic changes to stored preferences, connection modes or permissions.
 */
object DisplayProfilePolicy {
    enum class Profile(val fps: Int, val hevc: Boolean) {
        GENERIC(60, true),
        TS7(30, false),
        LEGACY(30, false),
    }

    @JvmStatic
    fun detect(sdk: Int, model: String?, manufacturer: String?, board: String?): Profile {
        if (sdk < 20) return Profile.LEGACY
        val fields = listOf(model, manufacturer, board).joinToString(" ") { it.orEmpty() }
            .lowercase(Locale.ROOT)
        if (fields.contains("sc7731e") || fields.contains("sp7731e") ||
            Regex("(^|[^a-z0-9])ts7([^a-z0-9]|$)").containsMatchIn(fields)) {
            return Profile.TS7
        }
        return Profile.GENERIC
    }
}
