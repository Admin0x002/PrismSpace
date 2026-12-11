package com.yzddmr6.prismspace.controller

import android.content.Context
import androidx.annotation.WorkerThread
import com.yzddmr6.prismspace.bridge.ApplySpaceGovernance
import com.yzddmr6.prismspace.bridge.BridgeTargets
import com.yzddmr6.prismspace.bridge.ProfileCommand
import com.yzddmr6.prismspace.bridge.QuerySpaceGovernance
import com.yzddmr6.prismspace.bridge.SpaceGovernanceReport
import com.yzddmr6.prismspace.prism.service.runProfileBridgeOperation
import com.yzddmr6.prismspace.shuttle.ShuttleOutcome

/**
 * Main-space client of 跨空间隔离策略. The profile owner is the only side allowed to set these
 * restrictions, so every read and write goes over the bridge into the space.
 */
internal object SpaceGovernanceClient {

    @WorkerThread
    fun read(context: Context, userId: Int): ShuttleOutcome<SpaceGovernanceReport> =
        govern(context, userId, QuerySpaceGovernance)

    @WorkerThread
    fun apply(context: Context, userId: Int, policies: Map<String, Boolean>): ShuttleOutcome<SpaceGovernanceReport> =
        govern(context, userId, ApplySpaceGovernance(policies))

    private fun govern(
        context: Context,
        userId: Int,
        command: ProfileCommand<SpaceGovernanceReport>,
    ): ShuttleOutcome<SpaceGovernanceReport> =
        runProfileBridgeOperation(context, target = BridgeTargets.profile(userId), command = command)
}