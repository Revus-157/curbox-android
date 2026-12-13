package neth.iecal.curbox.api

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.anti_stimulants.GrayScaleFilter
import neth.iecal.curbox.blockers.AppBlocker
import neth.iecal.curbox.blockers.FocusModeBlocker
import neth.iecal.curbox.blockers.KeywordBlocker
import neth.iecal.curbox.blockers.ReelBlocker
import neth.iecal.curbox.blockers.uihider.UiHider
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.FocusStatsEntity
import neth.iecal.curbox.hardcoded.allScripts
import neth.iecal.curbox.trackers.ReelsCountTracker
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.DndHelper
import neth.iecal.curbox.utils.TimeTools
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import neth.iecal.curbox.data.models.ManagedGroupPolicy
import neth.iecal.curbox.services.ManagedMediaNotificationListener

/**
 * Turns an API command into a real change in Curbox.
 *
 * Everything here mirrors what the in app screens already do: write the new state to DataStore
 * and send the matching refresh broadcast so the running services pick it up immediately. Going
 * through DataStore keeps API driven changes and in app changes perfectly consistent.
 */
object CurboxApiCommands {

    private const val TAG = "CurboxApi"

    /** Runs an action command. Returns true if it was understood and applied. */
    suspend fun runCommand(context: Context, commandName: String?, args: Bundle, callerPackage: String? = null): Boolean {
        val command = ApiCommand.fromNameOrNull(commandName) ?: return false
        val target = args.getString(CurboxApiContract.ARG_TARGET).orEmpty()
        val enable = args.getBoolean(CurboxApiContract.ARG_ENABLE, true)
        val minutes = args.getInt(CurboxApiContract.ARG_MINUTES, 25)

        val app = context.applicationContext
        val dataStore = DataStoreManager(app)

        return try {
            when (command) {
                ApiCommand.REPLACE_MANAGED_POLICIES -> {
                    val owner=requireNotNull(callerPackage)
                    val raw=requireNotNull(args.getString("policies"))
                    require(raw.length<=100_000)
                    val policies=Gson().fromJson<List<ManagedGroupPolicy>>(raw,object:TypeToken<List<ManagedGroupPolicy>>(){}.type)
                    dataStore.replaceManagedPoliciesForCaller(owner,requireNotNull(policies))
                    broadcast(app,AppBlocker.INTENT_ACTION_REFRESH_APP_BLOCKER)
                    broadcast(app,KeywordBlocker.INTENT_ACTION_REFRESH_CONFIG)
                }
                ApiCommand.START_FOCUS -> startFocus(app, dataStore, target, minutes)
                ApiCommand.STOP_FOCUS -> stopFocus(app, dataStore)
                ApiCommand.SET_APP_BLOCKER_GROUP -> setAppBlockerGroup(app, dataStore, target, enable)
                ApiCommand.SET_KEYWORD_BLOCKER -> setKeywordBlocker(app, dataStore, enable)
                ApiCommand.SET_KEYWORD_GROUP -> setKeywordGroup(app, dataStore, target, enable)
                ApiCommand.SET_REEL_BLOCKER -> setReelBlocker(app, dataStore, enable)
                ApiCommand.SET_UI_HIDER -> {
                    if (!BuildConfig.SUPPORTS_UI_HIDER) return false
                    setUiHider(app, dataStore, enable)
                }
                ApiCommand.SET_GRAYSCALE_GROUP -> setGrayscaleGroup(app, dataStore, target, enable)
                ApiCommand.SET_REEL_COUNTER -> setReelCounter(app, dataStore, enable)
                ApiCommand.SET_DND -> DndHelper.applyDndState(app, enable)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to run command $command", e)
            false
        }
    }

    private fun broadcast(context: Context, action: String) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName))
    }

    private suspend fun startFocus(context: Context, dataStore: DataStoreManager, groupId: String, minutes: Int) {
        val settings = dataStore.settings.first()
        val group = settings.manualFocusGroups.firstOrNull { it.groupId == groupId } ?: return
        val durationMs = minutes.coerceAtLeast(1) * 60_000L
        val now = System.currentTimeMillis()
        val endTimeInMillis = now + durationMs

        val statsDao = AppDatabase.getInstance(context).focusStatsDao()
        statsDao.insert(
            FocusStatsEntity(
                groupId = group.groupId,
                startTimeInMillis = now,
                estimatedEndTimeInMillis = endTimeInMillis,
                actualEndTimeInMillis = 0L,
                status = 0
            )
        )
        dataStore.setManualFocusStateToActive(
            group.groupId,
            durationMs,
            endTimeInMillis = endTimeInMillis
        )
        broadcast(context, FocusModeBlocker.INTENT_ACTION_REFRESH_FOCUS_MODE)
    }

    private suspend fun stopFocus(context: Context, dataStore: DataStoreManager) {
        val statsDao = AppDatabase.getInstance(context).focusStatsDao()
        val now = System.currentTimeMillis()
        for (session in statsDao.getRunningSessions()) {
            val actEnd = if (session.estimatedEndTimeInMillis < now) session.estimatedEndTimeInMillis else now
            statsDao.update(session.copy(status = 1, actualEndTimeInMillis = actEnd))
        }
        dataStore.setManualFocusStateToInactive()
        broadcast(context, FocusModeBlocker.INTENT_ACTION_REFRESH_FOCUS_MODE)
    }

    private suspend fun setAppBlockerGroup(context: Context, dataStore: DataStoreManager, groupId: String, enable: Boolean) {
        val settings = dataStore.settings.first()
        if (settings.blockedAppGroups.none { it.id == groupId }) return
        val updated = settings.blockedAppGroups.map {
            if (it.id == groupId) it.copy(isActive = enable) else it
        }
        dataStore.updateAppGroups(updated)
        broadcast(context, AppBlocker.INTENT_ACTION_REFRESH_APP_BLOCKER)
    }

    private suspend fun setKeywordBlocker(context: Context, dataStore: DataStoreManager, enable: Boolean) {
        dataStore.updateKeywordBlockerConfig { it.copy(isActive = enable) }
        broadcast(context, KeywordBlocker.INTENT_ACTION_REFRESH_CONFIG)
    }

    private suspend fun setKeywordGroup(context: Context, dataStore: DataStoreManager, groupId: String, enable: Boolean) {
        val settings = dataStore.settings.first()
        if (settings.keywordBlockerConfig.keywordGroups.none { it.id == groupId }) return
        dataStore.updateKeywordBlockerConfig { config ->
            config.copy(keywordGroups = config.keywordGroups.map {
                if (it.id == groupId) it.copy(isActive = enable) else it
            })
        }
        broadcast(context, KeywordBlocker.INTENT_ACTION_REFRESH_CONFIG)
    }

    private suspend fun setReelBlocker(context: Context, dataStore: DataStoreManager, enable: Boolean) {
        val settings = dataStore.settings.first()
        dataStore.updateReelBlockerConfig(settings.reelBlockerConfig.copy(isActive = enable))
        broadcast(context, ReelBlocker.INTENT_ACTION_REFRESH_REEL_BLOCKER)
    }

    private suspend fun setUiHider(context: Context, dataStore: DataStoreManager, enable: Boolean) {
        dataStore.updateUiHiderConfig { it.copy(isActive = enable) }
        broadcast(context, UiHider.INTENT_ACTION_REFRESH_UI_HIDER)
    }

    private suspend fun setGrayscaleGroup(context: Context, dataStore: DataStoreManager, groupId: String, enable: Boolean) {
        val settings = dataStore.settings.first()
        if (settings.grayscaleGroups.none { it.groupId == groupId }) return
        val updated = settings.grayscaleGroups.map {
            if (it.groupId == groupId) it.copy(isActive = enable) else it
        }
        dataStore.updateGrayscaleGroups(updated)
        broadcast(context, GrayScaleFilter.INTENT_ACTION_REFRESH_GRAYSCALE)
    }

    private suspend fun setReelCounter(context: Context, dataStore: DataStoreManager, enable: Boolean) {
        dataStore.updateReelCounterState(enable)
        broadcast(context, ReelsCountTracker.INTENT_ACTION_REFRESH_REEL_COUNTER)
    }

    /** Reads a state for a query. Returns the values the client can read, or null if unknown. */
    suspend fun queryState(context: Context, stateName: String?): Map<String, String>? {
        val state = ApiState.fromNameOrNull(stateName) ?: return null

        val app = context.applicationContext
        val dataStore = DataStoreManager(app)

        return when (state) {
            ApiState.FOCUS_ACTIVE -> {
                val settings = dataStore.settings.first()
                val (groupId, endTime) = settings.activeManualFocusGroupId
                val active = groupId != null && endTime > System.currentTimeMillis()
                val name = if (active) settings.manualFocusGroups.firstOrNull { it.groupId == groupId }?.groupName ?: "" else ""
                val remainingMin = if (active) (endTime - System.currentTimeMillis()) / 60_000L else 0L
                mapOf(
                    "active" to active.toString(),
                    CurboxApiContract.VAR_FOCUS_GROUP to name,
                    CurboxApiContract.VAR_FOCUS_REMAINING to remainingMin.toString()
                )
            }

            ApiState.SCREENTIME_TODAY -> {
                val settings = dataStore.settings.first()
                val ignored = settings.usageTrackerIgnoredApps.toSet()
                val today = TimeTools.getCurrentDate()
                val totalMs = AppDatabase.getInstance(app).appUsageDao().getForDate(today)
                    .filter { it.packageName !in ignored }
                    .sumOf { it.totalTime }
                val minutes = (totalMs / 60_000L).toString()
                mapOf(CurboxApiContract.VAR_SCREENTIME to minutes)
            }

            ApiState.REELS_TODAY -> {
                val today = TimeTools.getCurrentDate()
                val count = (AppDatabase.getInstance(app).reelStatsDao().getCount(today) ?: 0).toString()
                mapOf(CurboxApiContract.VAR_REELS to count)
            }
        }
    }

    /**
     * Lists the things a client can discover. Group kinds return the ids needed to target a group
     * with [runCommand]; STATUS returns a snapshot of every global toggle and the active focus.
     * Returns a List (or a Map for STATUS) ready to be serialized, or null if the kind is unknown.
     */
    suspend fun list(context: Context, kindName: String?): Any? {
        val kind = ApiList.fromNameOrNull(kindName) ?: return null
        val app = context.applicationContext
        val settings = DataStoreManager(app).settings.first()

        return when (kind) {
            ApiList.MANAGED_POLICIES -> settings.managedGroupPolicies
            ApiList.FOCUS_GROUPS -> settings.manualFocusGroups.map { g ->
                linkedMapOf(
                    "id" to g.groupId,
                    "name" to g.groupName,
                    "apps" to g.packages.size,
                    "websites" to g.keywords.size,
                    "blockMode" to g.blockMode.name,
                    "exitable" to g.exitable,
                    "autoTurnOnDnd" to g.autoTurnOnDnd
                )
            }

            ApiList.APP_BLOCKER_GROUPS -> settings.blockedAppGroups.map { g ->
                linkedMapOf(
                    "id" to g.id,
                    "name" to g.name,
                    "isActive" to g.isActive,
                    "apps" to g.selectedPackages.size,
                    "members" to g.selectedPackages
                )
            }

            ApiList.KEYWORD_GROUPS -> settings.keywordBlockerConfig.keywordGroups.map { g ->
                linkedMapOf(
                    "id" to g.id,
                    "name" to g.name,
                    "isActive" to g.isActive,
                    "keywords" to g.selectedKeywords.size,
                    "members" to g.selectedKeywords
                )
            }

            ApiList.GRAYSCALE_GROUPS -> settings.grayscaleGroups.map { g ->
                linkedMapOf(
                    "id" to g.groupId,
                    "name" to g.groupName,
                    "isActive" to g.isActive,
                    "apps" to g.packages.size
                )
            }

            ApiList.AUTO_DND_GROUPS -> settings.autoDndGroups.map { g ->
                linkedMapOf(
                    "id" to g.groupId,
                    "name" to g.groupName,
                    "autoTurnOnDnd" to g.autoTurnOnDnd
                )
            }

            ApiList.UI_HIDER_SCRIPTS -> if (!BuildConfig.SUPPORTS_UI_HIDER) emptyList() else settings.uiHiderConfig.allScripts().map { s ->
                linkedMapOf(
                    "id" to s.id,
                    "label" to s.label,
                    "packageName" to s.packageName,
                    "isEnabled" to s.isEnabled
                )
            }

            ApiList.STATUS -> {
                val (groupId, endTime) = settings.activeManualFocusGroupId
                val focusActive = groupId != null && endTime > System.currentTimeMillis()
                val focusName = if (focusActive) {
                    settings.manualFocusGroups.firstOrNull { it.groupId == groupId }?.groupName ?: ""
                } else ""
                val remaining = if (focusActive) (endTime - System.currentTimeMillis()) / 60_000L else 0L
                linkedMapOf(
                    "focusActive" to focusActive,
                    "focusGroup" to focusName,
                    "focusRemainingMinutes" to remaining,
                    "keywordBlocker" to settings.keywordBlockerConfig.isActive,
                    "reelBlocker" to settings.reelBlockerConfig.isActive,
                    "reelCounter" to settings.isReelCounterOn,
                    "uiHider" to (BuildConfig.SUPPORTS_UI_HIDER && settings.uiHiderConfig.isActive),
                    "mediaControlGranted" to ManagedMediaCapability.isGranted(app),
                    "managedMediaControl" to ManagedMediaCapability.status(app),
                    "managedMediaPackagesSupported" to true,
                    "blockerServiceEnabled" to BlockerHealth.isEnabledInSettings(app),
                    "blockerServiceRunning" to BlockerHealth.isRunning(app),
                    "browserMediaUriPresent" to
                        ManagedMediaNotificationListener.readBrowserMediaUriPresent(app)
                )
            }
        }
    }

    /** Reads a bounded data set without exposing Curbox's private database directly. */
    suspend fun queryData(context: Context, datasetName: String?, args: Bundle): Any? {
        val dataset = ApiDataset.fromNameOrNull(datasetName) ?: return null
        val today = LocalDate.now()
        val end = parseDateArgument(args, CurboxApiContract.ARG_END_DATE) ?: today
        val start = parseDateArgument(args, CurboxApiContract.ARG_START_DATE)
            ?: end.minusDays(DEFAULT_USAGE_DAYS - 1L)
        require(!start.isAfter(end)) { "start_date must not be after end_date" }
        require(ChronoUnit.DAYS.between(start, end) < MAX_USAGE_DAYS) {
            "usage range exceeds $MAX_USAGE_DAYS days"
        }

        val dates = generateSequence(start) { date ->
            date.plusDays(1).takeUnless { it.isAfter(end) }
        }.toList()
        val nativeToIso = dates.associate { TimeTools.dayKey(it) to it.toString() }
        val database = AppDatabase.getInstance(context.applicationContext)
        return when (dataset) {
            ApiDataset.APP_USAGE -> UsageDataApi.aggregateApps(
                rows = database.appUsageDao().getForDates(nativeToIso.keys.toList()),
                nativeToIsoDate = nativeToIso,
                startDate = start.toString(),
                endDate = end.toString(),
                timeZone = ZoneId.systemDefault().id,
            )
            ApiDataset.WEBSITE_USAGE -> {
                val rows = database.websiteStatsDao().getStatsForDates(nativeToIso.keys.toList())
                WebsiteUsageApi.aggregate(
                    rows = rows,
                    nativeToIsoDate = nativeToIso,
                    startDate = start.toString(),
                    endDate = end.toString(),
                    timeZone = ZoneId.systemDefault().id,
                )
            }
        }
    }

    private fun parseDateArgument(args: Bundle, key: String): LocalDate? {
        val raw = args.getString(key) ?: return null
        return runCatching { LocalDate.parse(raw) }
            .getOrElse { throw IllegalArgumentException("$key must be ISO YYYY-MM-DD", it) }
    }

    private const val DEFAULT_USAGE_DAYS = 2
    private const val MAX_USAGE_DAYS = 31
}
