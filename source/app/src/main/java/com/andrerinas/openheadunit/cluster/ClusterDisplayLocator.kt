package com.andrerinas.openheadunit.cluster

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Finds the instrument-cluster display (BYD projection layer, Hongqi H5 cluster
 * screen, or whatever secondary display the shared selection policy settles on).
 *
 * Selection itself is the pure [ClusterDisplaySelection] policy, shared by the
 * native CarPlay cluster stream and the mirror; this object only snapshots the
 * device's displays (name / size / flags), feeds the policy, and logs the
 * candidate list plus the winning reason so a real-device log shows exactly
 * why a screen was (or was not) picked.
 *
 * The candidate pool is **all** displays, not just the presentation category:
 * the H5 cluster screen and the landscape fallback may not be published as
 * presentation displays, and the overlay carrier can still draw on them. The
 * policy's tier order is what keeps an unrelated virtual display from winning
 * over a real cluster layer.
 */
object ClusterDisplayLocator {

    /** A display plus the snapshot the selection policy saw. */
    data class Candidate(
        val display: Display,
        val name: String,
        val width: Int = 0,
        val height: Int = 0,
        val flags: Int = 0,
    ) {
        fun info(): ClusterDisplaySelection.DisplayInfo =
            ClusterDisplaySelection.DisplayInfo(display.displayId, name, width, height, flags)
    }

    /** The winning candidate together with the policy's verdict. */
    data class Located(val candidate: Candidate, val selection: ClusterDisplaySelection.Selection)

    /**
     * Displays the window manager would let us present on.
     *
     * Kept for diagnostics (a display absent here but present in [allCandidates]
     * is one only the overlay/activity carriers might reach); selection no
     * longer restricts itself to this list.
     */
    fun presentationCandidates(context: Context): List<Candidate> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return emptyList()
        val manager = displayManager(context) ?: return emptyList()
        val displays = runCatching {
            manager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.toList().orEmpty()
        }.getOrElse { error ->
            AppLog.w("Cluster: presentation displays unavailable (${error.message})")
            emptyList()
        }
        return displays.map { snapshot(it) }
    }

    /** Every display the device reports, cluster candidates and main screen alike. */
    fun allCandidates(context: Context): List<Candidate> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return emptyList()
        val manager = displayManager(context) ?: return emptyList()
        val displays = runCatching { manager.displays?.toList().orEmpty() }.getOrElse { emptyList() }
        return displays.map { snapshot(it) }
    }

    /**
     * Runs the shared selection policy over all displays and logs the outcome.
     *
     * @param preferredName exact display name pinned by the user; wins over the
     *   automatic order when that exact display is present.
     * @param explicitDisplayId display id pinned by the user, or -1.
     * @return the winner, or null when no display is usable as a cluster screen
     *   (a normal outcome the caller treats as "feature unavailable").
     */
    fun select(
        context: Context,
        preferredName: String? = null,
        explicitDisplayId: Int = -1,
    ): Located? {
        val candidates = allCandidates(context)
        val infos = candidates.map { it.info() }
        val selection = ClusterDisplaySelection.select(infos, preferredName, explicitDisplayId)
        if (selection == null) {
            AppLog.i(
                "Cluster select: no usable cluster display; " +
                    "candidates=[${ClusterDisplaySelection.describe(infos)}]"
            )
            return null
        }
        AppLog.i(
            "Cluster select: candidates=[${ClusterDisplaySelection.describe(infos)}] -> " +
                "${selection.info.displayId}:${selection.info.name} " +
                "${selection.info.width}x${selection.info.height} " +
                "tier=${selection.tier} reason=${selection.reason}"
        )
        val winner = candidates.firstOrNull { it.display.displayId == selection.info.displayId }
            ?: return null
        return Located(winner, selection)
    }

    /** The cluster display to use, or null; see [select] for the logged verdict. */
    fun find(context: Context, preferredName: String?, explicitDisplayId: Int): Candidate? =
        select(context, preferredName, explicitDisplayId)?.candidate

    /** `displayId:name` for every display of the given list, for one-line diagnostics. */
    fun describe(candidates: List<Candidate>): String =
        if (candidates.isEmpty()) "none" else candidates.joinToString(",") { "${it.display.displayId}:${it.name}" }

    /** `displayId:name` for every display on the device, including ones we may not present on. */
    fun describeAll(context: Context): String = describe(allCandidates(context))

    /** `displayId:name(WxH)` for the presentation displays; size is best-effort (removal races). */
    fun describeDetailed(context: Context): String {
        val candidates = presentationCandidates(context)
        if (candidates.isEmpty()) return "none"
        return candidates.joinToString(",") { candidate ->
            "${candidate.display.displayId}:${candidate.name}(${candidate.width}x${candidate.height})"
        }
    }

    @Suppress("DEPRECATION")
    fun sizeOf(display: Display): Pair<Int, Int> {
        val point = android.graphics.Point()
        return runCatching {
            display.getRealSize(point)
            point.x to point.y
        }.getOrElse {
            display.width to display.height
        }
    }

    private fun snapshot(display: Display): Candidate {
        val (width, height) = sizeOf(display)
        return Candidate(
            display = display,
            name = display.name ?: "",
            width = width,
            height = height,
            flags = runCatching { display.flags }.getOrDefault(0),
        )
    }

    private fun displayManager(context: Context): DisplayManager? =
        context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
}
