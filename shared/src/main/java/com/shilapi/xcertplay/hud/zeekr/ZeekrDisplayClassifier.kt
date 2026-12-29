/*
 * DiPlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * Pure-Kotlin display classifier for Zeekr windshield HUD selection.
 * Uses only positive allowlist rules (L1-L3 + legacy 1024x576 non-private fallback)
 * and keeps unclassified presentation displays diagnostic-only so unknown screens
 * never auto-pop onto cluster, passenger, or rear displays.
 */
package com.shilapi.xcertplay.hud.zeekr

object ZeekrDisplayClassifier {
    /** Matches android.view.Display.DEFAULT_DISPLAY. */
    const val DEFAULT_DISPLAY_ID = 0
    /** Matches android.view.Display.FLAG_PRIVATE. */
    const val FLAG_PRIVATE = 1 shl 2
    /** Matches android.view.Display.FLAG_PRESENTATION. */
    const val FLAG_PRESENTATION = 1 shl 3

    enum class MatchLevel(val code: String) {
        L1_NAME("L1"),
        L2_SIZE("L2"),
        L3_HDMI("L3"),
        L2_LEGACY("L2L"),
        NONE("none"),
    }

    data class DisplaySnapshot(
        val id: Int,
        val name: String,
        val width: Int,
        val height: Int,
        val flags: Int,
        val isValid: Boolean = true,
        val inPresentationCategory: Boolean = false,
    ) {
        val hasPresentationFlag: Boolean get() = (flags and FLAG_PRESENTATION) != 0
        val isPrivate: Boolean get() = (flags and FLAG_PRIVATE) != 0
        val isPresentationCandidate: Boolean get() = hasPresentationFlag || inPresentationCategory
    }

    data class ClassifiedDisplay(
        val snapshot: DisplaySnapshot,
        val sanitizedName: String,
        val reason: String,
    )

    data class ClassificationResult(
        val selected: DisplaySnapshot?,
        val level: MatchLevel,
        val entries: List<ClassifiedDisplay>,
        val unclassifiedPresentations: List<ClassifiedDisplay>,
    ) {
        /**
         * One-line, redactor-safe diagnostic summary (avoids "name=" / "token=" keys).
         */
        fun diagnosticSummary(): String {
            val pick = selected?.let { "id=${it.id} nm=${sanitizeName(it.name)} ${it.width}x${it.height}" } ?: "none"
            val list = entries.joinToString("; ") { e ->
                val s = e.snapshot
                "id=${s.id} ${s.width}x${s.height} f=0x${s.flags.toString(16)} " +
                    "v=${if (s.isValid) 1 else 0} pc=${if (s.inPresentationCategory) 1 else 0} " +
                    "r=${e.reason} nm=${e.sanitizedName}"
            }
            return "HUD displays: total=${entries.size} pick=${level.code}($pick) [$list]"
        }
    }

    private val NAME_HINTS = listOf("hud", "head-up", "headup", "windshield")

    private val EXCLUSION_WORDS = listOf(
        "cluster" to "cluster",
        "instrument" to "instrument",
        "仪表" to "cluster",
        "center" to "center",
        "centre" to "center",
        "中控" to "center",
        "rear" to "rear",
        "后排" to "rear",
        "passenger" to "passenger",
        "副驾" to "passenger",
        "mirror" to "mirror",
        "后视" to "mirror",
        "virtual" to "virtual",
        "虚拟" to "virtual",
    )

    fun classify(displays: List<DisplaySnapshot>): ClassificationResult {
        val preReasons = HashMap<Int, String>(displays.size)
        val eligible = ArrayList<DisplaySnapshot>(displays.size)

        for (d in displays) {
            val pre = preExclusionReason(d)
            if (pre != null) {
                preReasons[d.id] = pre
            } else {
                eligible.add(d)
            }
        }

        // L1: Strong HUD name match on a valid, non-private, non-excluded presentation display.
        var level = MatchLevel.NONE
        var picked: DisplaySnapshot? = eligible.firstOrNull { d ->
            d.isPresentationCandidate && hasNameHint(d.name)
        }?.also { level = MatchLevel.L1_NAME }

        // L2: Verified 1024x576 (±5%) HUD geometry on a presentation display.
        if (picked == null) {
            picked = eligible.firstOrNull { d ->
                d.isPresentationCandidate && ZeekrDisplays.isHud(d.width, d.height)
            }?.also { level = MatchLevel.L2_SIZE }
        }

        // L3: Unique 800x480 HDMI display with FLAG_PRESENTATION.
        val hdmiCandidates = eligible.filter { d ->
            d.hasPresentationFlag && ZeekrDisplays.isHdmiHud(d.width, d.height, d.name)
        }
        if (picked == null && hdmiCandidates.size == 1) {
            picked = hdmiCandidates.single().also { level = MatchLevel.L3_HDMI }
        }

        // Legacy 1024x576 fallback: older firmware may omit FLAG_PRESENTATION/category on the
        // known 1024x576 HUD panel; keep it non-private and exclusion-checked.
        if (picked == null) {
            picked = eligible.firstOrNull { d ->
                !d.isPresentationCandidate && ZeekrDisplays.isHud(d.width, d.height)
            }?.also { level = MatchLevel.L2_LEGACY }
        }

        val entries = ArrayList<ClassifiedDisplay>(displays.size)
        val unclassified = ArrayList<ClassifiedDisplay>()
        for (d in displays) {
            val reason = when {
                picked != null && d.id == picked.id -> "sel:${level.code}"
                preReasons.containsKey(d.id) -> preReasons.getValue(d.id)
                d.hasPresentationFlag && hdmiCandidates.size > 1 && ZeekrDisplays.isHdmiHud(d.width, d.height, d.name) ->
                    "ambig_hdmi"
                d.isPresentationCandidate -> "unclass_pres"
                else -> "no_pres_flag"
            }
            val entry = ClassifiedDisplay(d, sanitizeName(d.name), reason)
            entries.add(entry)
            if ((reason == "unclass_pres" || reason == "ambig_hdmi") && picked?.id != d.id) {
                unclassified.add(entry)
            }
        }
        return ClassificationResult(picked, level, entries, unclassified)
    }

    private fun preExclusionReason(d: DisplaySnapshot): String? {
        if (d.id == DEFAULT_DISPLAY_ID) return "primary"
        if (!d.isValid) return "invalid"
        if (d.isPrivate) return "private_flag"
        exclusionWord(d.name)?.let { return "excl:$it" }
        if (ZeekrDisplays.isCluster(d.width, d.height) || ZeekrDisplays.isLegacyCluster(d.width, d.height, d.name)) {
            return "excl:cluster_geom"
        }
        if (ZeekrDisplays.isCenter(d.width, d.height)) return "excl:center_geom"
        return null
    }

    private fun exclusionWord(name: String): String? {
        val lower = name.lowercase()
        return EXCLUSION_WORDS.firstOrNull { (needle, _) -> lower.contains(needle) }?.second
    }

    private fun hasNameHint(name: String): Boolean {
        val lower = name.lowercase()
        return NAME_HINTS.any { lower.contains(it) }
    }

    fun sanitizeName(raw: String, maxLen: Int = 24): String {
        if (raw.isBlank()) return "unnamed"
        val sb = StringBuilder(minOf(raw.length, maxLen))
        for (c in raw.trim()) {
            if (sb.length >= maxLen) break
            sb.append(
                when {
                    c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '_' || c == '-' -> c
                    c.isWhitespace() -> '_'
                    else -> '?'
                },
            )
        }
        return sb.toString().ifEmpty { "unnamed" }
    }
}
