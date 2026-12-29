package com.sendspin.projectm

/**
 * Tiered preset library packs for disk-constrained Android TVs.
 *
 * - [STARTER] (~100–250 curated .milk files across every vibe category) — default
 *   for new installs and when free space is low.
 * - [FULL] (~9.8k presets, historical library) — opt-in upgrade when disk allows.
 */
enum class PresetPack(val label: String) {
    STARTER("Starter pack"),
    FULL("Full library");

    companion object {
        fun fromKey(key: String?): PresetPack =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: STARTER
    }
}

/**
 * Pure policy for which pack to extract. Unit-tested without Android.
 *
 * Rules:
 * 1. Prefer the user's [preferred] pack when free space allows.
 * 2. Under disk pressure, force [PresetPack.STARTER] even if the user asked for FULL.
 * 3. Never auto-downgrade an already-extracted FULL library (caller passes
 *    [alreadyHasFull] = true and we honor FULL regardless of free space for the
 *    "keep existing" path — re-extraction of FULL still needs free space).
 */
object PresetPackPolicy {
    /** ~50 MB headroom for starter extract + textures + runtime. */
    const val STARTER_MIN_FREE_BYTES: Long = 50L * 1024L * 1024L

    /** ~200 MB headroom for full ~131 MB extract + textures + runtime. */
    const val FULL_MIN_FREE_BYTES: Long = 200L * 1024L * 1024L

    /** Extracted milk count above this ⇒ treat cache as a FULL library (migration). */
    const val FULL_COUNT_THRESHOLD = 500

    /**
     * @param preferred user preference (default STARTER for new installs)
     * @param freeBytes usable bytes on the cache filesystem
     * @param alreadyHasFull true when the on-disk cache is already a FULL pack
     *        and we are only checking whether to re-extract
     * @param reExtracting when true, FULL requires [FULL_MIN_FREE_BYTES]; when
     *        false and [alreadyHasFull], keep FULL without a free-space gate
     */
    fun resolve(
        preferred: PresetPack,
        freeBytes: Long,
        alreadyHasFull: Boolean = false,
        reExtracting: Boolean = false,
    ): PresetPack {
        if (preferred == PresetPack.FULL) {
            if (!reExtracting && alreadyHasFull) return PresetPack.FULL
            if (freeBytes >= FULL_MIN_FREE_BYTES) return PresetPack.FULL
            return PresetPack.STARTER
        }
        // Grandfathered FULL: a cache that already holds the full library keeps
        // it across content re-extractions (space permitting) — the same
        // no-downgrade principle the warm path applies. Without this, a
        // VERSION bump silently shrank a FULL device to STARTER (2026-08-15).
        if (alreadyHasFull && freeBytes >= FULL_MIN_FREE_BYTES) return PresetPack.FULL
        // STARTER preferred — still need a little free space
        if (freeBytes < STARTER_MIN_FREE_BYTES && !alreadyHasFull) {
            // Caller may still attempt starter; surface pressure via return value
            // only when even starter is risky. We still return STARTER so extract
            // can try (and fail loudly) rather than silently doing nothing.
            return PresetPack.STARTER
        }
        return PresetPack.STARTER
    }

    /** Parse a starter_presets.txt body into category/stem ids. */
    fun parseStarterList(text: String): Set<String> {
        return text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                // Accept "category/stem" or "category/stem.milk"
                if (line.endsWith(".milk")) line.removeSuffix(".milk") else line
            }
            .filter { it.contains('/') }
            .toSet()
    }

    fun isFullLibraryCount(extractedCount: Int): Boolean =
        extractedCount >= FULL_COUNT_THRESHOLD
}
