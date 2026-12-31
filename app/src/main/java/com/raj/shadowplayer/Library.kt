package com.raj.shadowplayer

import android.content.Context

/** Favorites and "recently played" for the library. Stored in the same preferences file as the rest of the app. */
object Library {
    private const val FAV = "fav_keys"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("shadowplayer", Context.MODE_PRIVATE)

    fun favorites(ctx: Context): Set<String> = HashSet(prefs(ctx).getStringSet(FAV, emptySet()) ?: emptySet())

    /** Flips the favorite state of a video; returns the new state. */
    fun toggleFavorite(ctx: Context, key: String): Boolean {
        val p = prefs(ctx)
        val set = HashSet(p.getStringSet(FAV, emptySet()) ?: emptySet())
        val now = if (set.contains(key)) { set.remove(key); false } else { set.add(key); true }
        p.edit().putStringSet(FAV, set).apply()
        return now
    }

    fun markPlayed(ctx: Context, key: String) {
        val p = prefs(ctx)
        p.edit().putLong("lp_$key", System.currentTimeMillis()).putInt("pc_$key", p.getInt("pc_$key", 0) + 1).apply()
    }

    fun playCount(ctx: Context, key: String): Int = prefs(ctx).getInt("pc_$key", 0)

    /** Takes a video out of "recently watched" and "watched often" (the resume position stays). */
    fun forget(ctx: Context, key: String) {
        prefs(ctx).edit().remove("lp_$key").remove("pc_$key").apply()
    }

    fun setWatched(ctx: Context, key: String, fraction: Float) {
        prefs(ctx).edit().putFloat("wf_$key", fraction.coerceIn(0f, 1f)).apply()
    }

    /** How much of the video was watched, 0..1. Videos watched before this was recorded use the resume position. */
    fun watched(ctx: Context, key: String, durationMs: Long): Float {
        val p = prefs(ctx)
        val saved = p.getFloat("wf_$key", -1f)
        if (saved >= 0f) return saved
        return if (durationMs > 0L) (p.getLong("pos_$key", 0L).toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    }

    /** True for a video that was never opened or watched: newly added or newly synced ones. */
    fun isNew(ctx: Context, key: String, durationMs: Long): Boolean =
        lastPlayed(ctx, key) == 0L && playCount(ctx, key) == 0 &&
            prefs(ctx).getLong("pos_$key", 0L) == 0L && watched(ctx, key, durationMs) <= 0f

    fun lastPlayed(ctx: Context, key: String): Long = prefs(ctx).getLong("lp_$key", 0L)
}
