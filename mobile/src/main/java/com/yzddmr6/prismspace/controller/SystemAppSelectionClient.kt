package com.yzddmr6.prismspace.controller

import android.content.Context
import androidx.annotation.WorkerThread
import com.yzddmr6.prismspace.analytics.DiagnosticLog
import com.yzddmr6.prismspace.bridge.ApplySystemAppSelection
import com.yzddmr6.prismspace.bridge.BlockableAppEntry
import com.yzddmr6.prismspace.bridge.BlockableAppsPage
import com.yzddmr6.prismspace.bridge.BridgeTargets
import com.yzddmr6.prismspace.bridge.MAX_SYSTEM_APP_SELECTION_CHANGES
import com.yzddmr6.prismspace.bridge.QueryBlockableAppsPage
import com.yzddmr6.prismspace.bridge.QuerySystemAppSelectionPage
import com.yzddmr6.prismspace.bridge.SelectionFinish
import com.yzddmr6.prismspace.bridge.SystemAppApplyReportDto
import com.yzddmr6.prismspace.bridge.SystemAppChoice
import com.yzddmr6.prismspace.bridge.SystemAppOverrideChange
import com.yzddmr6.prismspace.bridge.SystemAppSelectionEntry
import com.yzddmr6.prismspace.bridge.SystemAppSelectionPage
import com.yzddmr6.prismspace.data.PrismAppListProvider
import com.yzddmr6.prismspace.shuttle.ShuttleOutcome
import com.yzddmr6.prismspace.failure.Failure
import com.yzddmr6.prismspace.failure.FailureReason
import com.yzddmr6.prismspace.prism.service.runProfileBridgeOperation
import com.yzddmr6.prismspace.provisioning.SelectionStatus
import com.yzddmr6.prismspace.util.UserHandles

/** Profile-side selection state read by the main space; the main space keeps no copy of it. */
internal data class SystemAppSelectionState(val status: SelectionStatus?, val entries: List<SystemAppSelectionEntry>)

/**
 * Main-space client of the profile-side system app policy. Every add/remove of a system app goes
 * through [ApplySystemAppSelection]; the result is the only evidence the UI may report.
 */
internal object SystemAppSelectionClient {

    @WorkerThread
    fun readSelection(context: Context, userId: Int, pageLimit: Int = MAX_PAGES): ShuttleOutcome<SystemAppSelectionState> {
        val entries = ArrayList<SystemAppSelectionEntry>()
        var status: SelectionStatus? = null
        var page = 0
        while (page < pageLimit) {
            val result = runProfileBridgeOperation(
                context,
                target = BridgeTargets.profile(userId),
                command = QuerySystemAppSelectionPage(page),
            )
            val value = (result as? ShuttleOutcome.Value<SystemAppSelectionPage>)?.value
                ?: return result.failure()
            status = value.status
            entries += value.entries
            if (!value.hasMore) return ShuttleOutcome.Value(SystemAppSelectionState(status, entries))
            page++
        }
        return ShuttleOutcome.Failed(Failure(FailureReason.Unexpected, "system_apps.query_selection", "exceeded $pageLimit pages", userId))
    }

    /**
     * Every installed, non-critical system package of the space, with labels resolved in the
     * profile. Used by the "space apps" screen; the same [apply] call applies choices.
     */
    @WorkerThread
    fun readBlockableApps(
        context: Context,
        userId: Int,
        pageLimit: Int = MAX_PAGES,
    ): ShuttleOutcome<List<BlockableAppEntry>> {
        val entries = ArrayList<BlockableAppEntry>()
        var page = 0
        while (page < pageLimit) {
            val result = runProfileBridgeOperation(
                context,
                target = BridgeTargets.profile(userId),
                command = QueryBlockableAppsPage(page),
            )
            val value = (result as? ShuttleOutcome.Value<BlockableAppsPage>)?.value
                ?: return result.failure()
            entries += value.entries
            if (!value.hasMore) return ShuttleOutcome.Value(entries)
            page++
        }
        return ShuttleOutcome.Failed(Failure(FailureReason.Unexpected, "system_apps.query_blockable", "exceeded $pageLimit pages", userId))
    }

    @WorkerThread
    fun readStatus(context: Context, userId: Int): ShuttleOutcome<SelectionStatus?> {
        val result = runProfileBridgeOperation(
            context,
            target = BridgeTargets.profile(userId),
            command = QuerySystemAppSelectionPage(0, 1),
        )
        val value = (result as? ShuttleOutcome.Value<SystemAppSelectionPage>)?.value ?: return result.failure()
        return ShuttleOutcome.Value(value.status)
    }

    /**
     * Sends [changes] in bounded chunks; only the last chunk carries [finish]. Reports of later
     * chunks win for a package, so a target flipped by the final status change is reported last.
     */
    @WorkerThread
    fun apply(
        context: Context,
        userId: Int,
        changes: List<SystemAppOverrideChange>,
        finish: SelectionFinish?,
    ): ShuttleOutcome<SystemAppApplyReportDto> {
        val chunks = chunkSelection(changes)
        val merged = LinkedHashMap<String, Int>()
        val ignored = LinkedHashSet<String>()
        chunks.forEachIndexed { index, chunk ->
            val last = index == chunks.lastIndex
            val result = runProfileBridgeOperation(
                context,
                target = BridgeTargets.profile(userId),
                command = ApplySystemAppSelection(chunk, if (last) finish else null),
            )
            val report = (result as? ShuttleOutcome.Value<SystemAppApplyReportDto>)?.value ?: return result.failure()
            report.available.forEach { merged[it] = AVAILABLE }
            report.unavailable.forEach { merged[it] = UNAVAILABLE }
            report.absent.forEach { merged[it] = ABSENT }
            report.failed.forEach { merged[it] = FAILED }
            ignored += report.ignoredCritical
        }
        fun with(kind: Int) = merged.filterValues { it == kind }.keys.toList()
        // The profile is the source of truth, but it dies with the space. Keep the parent-side
        // mirror in sync so a rebuilt space gets its choices back.
        SystemAppOverridesMirror.record(context, userId, changes.filterNot { it.pkg in ignored })
        return ShuttleOutcome.Value(SystemAppApplyReportDto(with(AVAILABLE), with(UNAVAILABLE), with(ABSENT), with(FAILED), ignored.toList()))
    }

    /**
     * Replays the parent-side mirror into a space the mirror has not seen (a rebuilt space), so a
     * rebuild no longer throws the user's choices away.
     * @return how many overrides were replayed; 0 when there was nothing to restore.
     */
    @WorkerThread
    fun restoreMirrorIfNeeded(context: Context, userId: Int): Int {
        val changes = SystemAppOverridesMirror.takePendingRestore(context, userId) ?: return 0
        val result = apply(context, userId, changes, finish = null)
        return if (result is ShuttleOutcome.Value) {
            SystemAppOverridesMirror.confirmRestored(context, userId)
            DiagnosticLog.i(TAG, "mirror restored user=$userId changes=${changes.size}")
            changes.size
        } else {
            DiagnosticLog.w(TAG, "mirror restore failed user=$userId result=${result.javaClass.simpleName}")
            0
        }
    }

    /** Single-package add/remove from the space page or the clone flow, then local bookkeeping. */
    @WorkerThread
    fun setAvailable(context: Context, userId: Int, pkg: String, available: Boolean): ShuttleOutcome<SystemAppApplyReportDto> {
        val choice = if (available) SystemAppChoice.Enabled else SystemAppChoice.Disabled
        val result = apply(context, userId, listOf(SystemAppOverrideChange(pkg, choice)), finish = null)
        (result as? ShuttleOutcome.Value)?.value?.let { record(context, userId, it, setOf(pkg)) }
        return result
    }

    /**
     * Mirrors a policy report into the main-space list cache until the next profile snapshot. Only
     * packages the user chose count as enabled clones; the profile side stays the single truth.
     */
    fun record(context: Context, userId: Int, report: SystemAppApplyReportDto, chosen: Set<String>) {
        PrismAppListProvider.getInstance(context).applyPolicyResult(
            UserHandles.of(userId), report.available, report.unavailable, report.available.filter { it in chosen })
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> ShuttleOutcome<*>.failure(): ShuttleOutcome<T> = when (this) {
        is ShuttleOutcome.Value -> ShuttleOutcome.Failed(Failure(FailureReason.Unexpected, "system_apps.selection", "empty result"))
        else -> this as ShuttleOutcome<T>
    }

    private const val AVAILABLE = 0
    private const val UNAVAILABLE = 1
    private const val ABSENT = 2
    private const val FAILED = 3
    private const val MAX_PAGES = 50
    private const val TAG = "Prism.SysAppClient"
}

/** Chunks a selection to the bridge bound; an empty selection is still one (finish-carrying) chunk. */
internal fun chunkSelection(changes: List<SystemAppOverrideChange>): List<List<SystemAppOverrideChange>> =
    if (changes.isEmpty()) listOf(emptyList()) else changes.chunked(MAX_SYSTEM_APP_SELECTION_CHANGES)
