/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.games

import android.accounts.Account
import android.accounts.AccountManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.text.TextUtils
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.android.volley.NetworkError
import com.android.volley.TimeoutError
import com.android.volley.VolleyError
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.Scopes
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.drive.Contents
import com.google.android.gms.drive.DriveId
import com.google.android.gms.games.GameColumns
import com.google.android.gms.games.GamesStatusCodes
import com.google.android.gms.games.Player
import com.google.android.gms.games.PlayerColumns
import com.google.android.gms.games.PlayerEntity
import com.google.android.gms.games.playergameevent.PlayerGameEvent
import com.google.android.gms.games.internal.IGamesCallbacks
import com.google.android.gms.games.internal.IGamesClient
import com.google.android.gms.games.internal.IGamesService
import com.google.android.gms.games.snapshot.SnapshotColumns
import com.google.android.gms.games.snapshot.SnapshotMetadataChangeEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.microg.gms.BaseService
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthPrefs
import org.microg.gms.auth.signin.checkAccountAuthStatus
import org.microg.gms.auth.signin.getServerAuthTokenManager
import org.microg.gms.common.Constants
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.games.achievements.AchievementsApiClient
import org.microg.gms.games.achievements.AchievementDefinitionsListResponse
import org.microg.gms.games.achievements.PlayerAchievement
import org.microg.gms.games.achievements.getAchievementState
import org.microg.gms.games.leaderboards.LeaderboardsApiClient
import org.microg.gms.games.leaderboards.SubmitLeaderboardScoreResponse
import org.microg.gms.games.snapshot.SnapshotsDataClient
import org.microg.gms.games.utils.AccountPromptManager
import org.microg.gms.utils.warnOnTransactionIssues
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.regex.Pattern

private const val TAG = "GamesService"

class GamesService : BaseService(TAG, GmsService.GAMES) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackageOrImpersonation(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")

        fun sendSignInRequired(account: Account? = null) {
            Log.d(TAG, "Sending SIGN_IN_REQUIRED to $packageName")
            callback.onPostInitCompleteWithConnectionInfo(ConnectionResult.SIGN_IN_REQUIRED, null, ConnectionInfo().apply {
                params = bundleOf(
                    "pendingIntent" to PendingIntentCompat.getActivity(
                        this@GamesService,
                        packageName.hashCode(),
                        Intent(this@GamesService, GamesSignInActivity::class.java).apply {
                            putExtra(EXTRA_GAME_PACKAGE_NAME, request.packageName)
                            putExtra(EXTRA_ACCOUNT, account)
                            putExtra(EXTRA_SCOPES, request.scopes)
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT,
                        false
                    )
                )
            })
        }

        lifecycleScope.launchWhenStarted {
            try {
                val scopes = request.scopes.toList().realScopes
                Log.d(TAG, "handleServiceRequest scopes to ${scopes.joinToString(" ")}")

                val currentAccount = if (request.account?.name == AuthConstants.DEFAULT_ACCOUNT) {
                    GamesConfigurationService.getDefaultAccount(this@GamesService, packageName)
                } else {
                    request.account
                }
                val account = currentAccount
                    ?: GamesConfigurationService.getDefaultAccount(this@GamesService, GAMES_PACKAGE_NAME)
                    ?: AccountManager.get(this@GamesService).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE).find { targetAccount ->
                        checkAccountAuthStatus(this@GamesService, packageName, arrayListOf(Scope(Scopes.GAMES_LITE)), targetAccount) }
                    ?: return@launchWhenStarted sendSignInRequired()

                val authManager = AuthManager(this@GamesService, account.name, packageName, "oauth2:${scopes.joinToString(" ")}")
                if (!authManager.isPermitted && !AuthPrefs.isTrustGooglePermitted(this@GamesService)) {
                    return@launchWhenStarted sendSignInRequired(account)
                }

                try {
                    if (!performGamesSignIn(this@GamesService, packageName, account, scopes = scopes)) {
                        Log.d(TAG, "performGamesSignIn fail, sign in required")
                        return@launchWhenStarted sendSignInRequired(account)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "performGamesSignIn exception, sign in required", e)
                    return@launchWhenStarted sendSignInRequired(account)
                }

                GamesConfigurationService.setDefaultAccount(this@GamesService, packageName, account)

                val player = JSONObject(GamesConfigurationService.getPlayer(this@GamesService, account, packageName)).toPlayer()

                // RE changes start
                // The connecting popup used a system overlay window, which is not supported
                // because SYSTEM_ALERT_WINDOW is not declared.
                if (false) {
                    val showConnectingPopup = request.extras.getBoolean(EXTRA_SHOW_CONNECTING_POPUP, false)
                    if (showConnectingPopup) {
                        Log.d(TAG, "handleServiceRequest: showConnectingPopup")
                        AccountPromptManager.getInstance(this@GamesService).show(player.displayName, player.iconImageUrl)
                    }
                }
                // RE changes end

                val service = GamesServiceImpl(this@GamesService, lifecycle, packageName, account, player)
                callback.onPostInitCompleteWithConnectionInfo(
                    CommonStatusCodes.SUCCESS, service, ConnectionInfo().apply {
                        if (!player.playerId.isNullOrBlank() && scopes.any {
                                it.scopeUri == Scopes.GAMES_LITE || it.scopeUri == Scopes.GAMES
                            }) {
                            features = arrayOf(Feature("games_player_game_events", 1))
                        }
                    }
                )
                Log.d(TAG, "Games connection established for $packageName")
            } catch (e: Exception) {
                Log.w(TAG, e)
                runCatching { callback.onPostInitCompleteWithConnectionInfo(ConnectionResult.INTERNAL_ERROR, null, null) }
            }
        }
    }
}

class GamesServiceImpl(val context: Context, override val lifecycle: Lifecycle, val packageName: String, val account: Account, player: Player) :
    IGamesService.Stub(), LifecycleOwner {

    @Volatile var player: Player = player
        private set

    private val pattern: Pattern = Pattern.compile("[0-9a-zA-Z-._~]{1,100}")
    private var saveName: String? = null

    private suspend fun gamesToken(): String = withContext(Dispatchers.IO) {
        AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE)
            .apply { isPermitted = true }.requestAuth(true).auth
    } ?: throw IllegalStateException("Games authorization unavailable")

    private fun gameAppId(): String? = runCatching {
        context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            .metaData?.getString("com.google.android.gms.games.APP_ID")
    }.getOrNull()

    override fun clientDisconnecting(clientId: Long) {
        Log.d(TAG, "Not yet implemented: clientDisconnecting($clientId)")
    }

    override fun signOut(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "signOut called")
        lifecycleScope.launchWhenStarted {
            GamesConfigurationService.setDefaultAccount(context, packageName, null)
            callbacks?.onSignOutComplete()
        }
    }

    override fun getAppId(): String? {
        return gameAppId()
    }

    override fun getConnectionHint(): Bundle? {
        return null
    }

    override fun showWelcomePopup(windowToken: IBinder?, extraArgs: Bundle?) {
        runCatching { extraArgs?.keySet() }
        Log.d(TAG, "Not yet implemented: showWelcomePopup($windowToken, $extraArgs)")
    }

    override fun cancelPopups() {
        Log.d(TAG, "Not yet implemented: cancelPopups")
    }

    override fun getCurrentAccountName(): String? {
        return account.name
    }

    override fun loadGameplayAclInternal(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadGameplayAclInternal($gameId)")
    }

    override fun updateGameplayAclInternal(callbacks: IGamesCallbacks?, gameId: String?, aclData: String?) {
        Log.d(TAG, "Not yet implemented: updateGameplayAclInternal($gameId, $aclData)")
    }

    override fun loadFAclInternal(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadFAclInternal($gameId)")
    }

    override fun updateFAclInternal(callbacks: IGamesCallbacks?, gameId: String?, allCirclesVisible: Boolean, circleIds: LongArray?) {
        Log.d(TAG, "Not yet implemented: updateFAclInternal($gameId, $allCirclesVisible, $circleIds)")
    }

    override fun getCurrentPlayerId(): String? {
        return player.playerId
    }

    override fun getCurrentPlayer(): DataHolder? {
        val player = player
        return if (player is PlayerEntity) {
            playerData(player, GamesStatusCodes.OK.code)
        } else {
            DataHolder.builder(PlayerColumns.CURRENT_PLAYER_COLUMNS.toTypedArray()).build(CommonStatusCodes.SIGN_IN_REQUIRED)
        }
    }

    override fun loadPlayer(callbacks: IGamesCallbacks?, playerId: String?) {
        loadPlayerV2(callbacks, playerId, false)
    }

    override fun loadPlayerV2(callbacks: IGamesCallbacks?, playerId: String?, forceReload: Boolean) {
        if (callbacks == null) return
        // Start immediately so even a destroyed lifecycle returns an interrupted result.
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val cached = player as? PlayerEntity
            val isCurrentPlayer = playerId == null || playerId == "me" || playerId == cached?.playerId
            val result = try {
                currentCoroutineContext().ensureActive()
                val loaded = if (!forceReload && isCurrentPlayer && cached != null) {
                    cached
                } else {
                    val response = fetchPlayer(context, gamesToken(), if (isCurrentPlayer) "me" else playerId!!)
                    val fresh = response.toPlayer()
                    if (isCurrentPlayer) {
                        GamesConfigurationService.setPlayer(context, account, response.toString(), packageName)
                        player = fresh
                    }
                    fresh
                }
                playerData(loaded, GamesStatusCodes.OK.code)
            } catch (e: CancellationException) {
                deliver(DataHolder.empty(GamesStatusCodes.INTERRUPTED.code), callbacks::onPlayersLoaded)
                throw e
            } catch (e: Exception) {
                val networkFailure = e.isNetworkFailure()
                if (networkFailure && isCurrentPlayer && cached != null) {
                    playerData(cached, GamesStatusCodes.NETWORK_ERROR_STALE_DATA.code)
                } else {
                    DataHolder.empty(if (networkFailure) GamesStatusCodes.NETWORK_ERROR_NO_DATA.code else GamesStatusCodes.INTERNAL_ERROR.code)
                }
            }
            deliver(result, callbacks::onPlayersLoaded)
        }
    }

    private fun Exception.isNetworkFailure() = this is IOException || this is NetworkError || this is TimeoutError ||
        (this is VolleyError && (networkResponse?.statusCode ?: 0) >= 500)

    private fun Exception.gamesFailure() = when {
        this is CancellationException -> GamesStatusCodes.INTERRUPTED
        isNetworkFailure() -> GamesStatusCodes.NETWORK_ERROR_OPERATION_FAILED
        else -> GamesStatusCodes.INTERNAL_ERROR
    }

    // A disconnected client must not turn a completed request into a second callback.
    private inline fun deliver(result: DataHolder, callback: (DataHolder) -> Unit) {
        result.use {
            try {
                callback(it)
            } catch (e: RemoteException) {
                Log.d(TAG, "Games callback disconnected")
            }
        }
    }

    private fun playerData(value: PlayerEntity, statusCode: Int): DataHolder =
        DataHolder.builder(PlayerColumns.CURRENT_PLAYER_COLUMNS.toTypedArray()).withRow(value.toContentValues()).build(statusCode)

    override fun loadInvitablePlayers(callbacks: IGamesCallbacks?, pageSize: Int, expandCachedData: Boolean, forceReload: Boolean) {
        Log.d(TAG, "Not yet implemented: loadInvitablePlayers($pageSize, $expandCachedData, $forceReload)")
    }

    override fun submitScore(callbacks: IGamesCallbacks?, leaderboardId: String?, score: Long) {
        submitScoreInternal(callbacks, leaderboardId, score, null)
    }

    private fun submitScoreInternal(callbacks: IGamesCallbacks?, leaderboardId: String?, score: Long, scoreTag: String?) {
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var status = GamesStatusCodes.OK
            val response = try {
                currentCoroutineContext().ensureActive()
                require(!leaderboardId.isNullOrBlank()) { "Missing leaderboard ID" }
                LeaderboardsApiClient.submitLeaderboardScores(context, gamesToken(), leaderboardId, score.toString(), scoreTag)
            } catch (e: Exception) {
                status = e.gamesFailure()
                Log.w(TAG, "Score submission failed: $status")
                null
            }
            if (callbacks != null) {
                deliver(scoreSubmissionData(leaderboardId.orEmpty(), score, scoreTag, response, status.code),
                    callbacks::onScoreSubmitted)
            }
        }
    }

    private fun scoreSubmissionData(
        leaderboardId: String, score: Long, scoreTag: String?,
        response: SubmitLeaderboardScoreResponse?, statusCode: Int
    ): DataHolder {
        // Play Games SDK 21.0.0 constructs ScoreSubmissionData from exactly
        // three rows, indexed daily (0), weekly (1), then all-time (2).
        val columns = arrayOf("leaderboardId", "playerId", "timeSpan", "hasResult", "rawScore", "formattedScore", "newBest", "scoreTag")
        val builder = DataHolder.builder(columns)
        val playerId = player.playerId
        for ((index, span) in listOf("DAILY", "WEEKLY", "ALL_TIME").withIndex()) {
            val newBest = response?.beatenScoreTimeSpans?.any { it.equals(span, ignoreCase = true) } == true
            val previousBest = response?.unbeatenScores?.firstOrNull { it.timeSpan?.equals(span, ignoreCase = true) == true }
            val hasResult = newBest || previousBest != null
            builder.withRow(ContentValues().apply {
                put("leaderboardId", leaderboardId)
                put("playerId", playerId)
                put("timeSpan", index)
                put("hasResult", hasResult)
                put("rawScore", if (newBest) score else previousBest?.score?.toLongOrNull() ?: 0L)
                put("formattedScore", if (newBest) response?.formattedScore?.takeIf { it.isNotBlank() } ?: score.toString() else previousBest?.formattedScore)
                put("newBest", newBest)
                put("scoreTag", if (newBest) response?.scoreTag?.takeIf { it.isNotEmpty() } ?: scoreTag else previousBest?.scoreTag)
            })
        }
        return builder.build(statusCode)
    }

    override fun loadLeaderboards(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadLeaderboards")
    }

    override fun loadLeaderboard(callbacks: IGamesCallbacks?, leaderboardId: String?) {
        Log.d(TAG, "Not yet implemented: loadLeaderboard($leaderboardId)")
    }

    override fun loadTopScores(
        callbacks: IGamesCallbacks?,
        leaderboardId: String?,
        span: Int,
        leaderboardCollection: Int,
        maxResults: Int,
        forceReload: Boolean
    ) {
        Log.d(TAG, "Not yet implemented: loadTopScores($leaderboardId, $span, $leaderboardCollection, $maxResults, $forceReload)")
    }

    override fun loadPlayerCenteredScores(
        callbacks: IGamesCallbacks?,
        leaderboardId: String?,
        span: Int,
        leaderboardCollection: Int,
        maxResults: Int,
        forceReload: Boolean
    ) {
        Log.d(TAG, "Not yet implemented: loadPlayerCenteredScores($leaderboardId, $span, $leaderboardCollection, $maxResults, $forceReload)")
    }

    override fun loadMoreScores(callbacks: IGamesCallbacks?, previousheader: Bundle?, maxResults: Int, pageDirection: Int) {
        runCatching { previousheader?.keySet() }
        Log.d(TAG, "Not yet implemented: loadMoreScores($previousheader, $maxResults, $pageDirection)")
    }

    override fun loadAchievements(callbacks: IGamesCallbacks?) {
        loadAchievementsV2(callbacks, false)
    }

    override fun revealAchievement(callbacks: IGamesCallbacks?, achievementId: String, windowToken: IBinder?, extraArgs: Bundle?) {
        Log.d(TAG, "Method revealAchievement($achievementId, $windowToken, $extraArgs) Called")
        lifecycleScope.launchWhenStarted {
            runCatching {
                val authResponse = withContext(Dispatchers.IO) {
                    AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE).apply { isPermitted = true }.requestAuth(true)
                }
                var oauthToken: String? = null
                if (authResponse.auth?.let { oauthToken = it } == null) {
                    throw RuntimeException("oauthToken is null")
                }
                AchievementsApiClient.revealAchievement(context, oauthToken!!, achievementId)
                callbacks?.onAchievementUpdated(Status.SUCCESS.statusCode, achievementId)
            }.onFailure {
                Log.d(TAG, "revealAchievement: error", it)
                callbacks?.onAchievementUpdated(Status.INTERNAL_ERROR.statusCode, achievementId)
            }
        }
    }

    override fun unlockAchievement(callbacks: IGamesCallbacks?, achievementId: String, windowToken: IBinder?, extraArgs: Bundle?) {
        Log.d(TAG, "Method unlockAchievement($achievementId, $windowToken, $extraArgs) Called")
        lifecycleScope.launchWhenStarted {
            runCatching {
                val authResponse = withContext(Dispatchers.IO) {
                    AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE).apply { isPermitted = true }.requestAuth(true)
                }
                var oauthToken: String? = null
                if (authResponse.auth?.let { oauthToken = it } == null) {
                    throw RuntimeException("oauthToken is null")
                }
                AchievementsApiClient.unlockAchievement(context, oauthToken!!, achievementId)
                callbacks?.onAchievementUpdated(Status.SUCCESS.statusCode, achievementId)
            }.onFailure {
                Log.d(TAG, "unlockAchievement: error", it)
                callbacks?.onAchievementUpdated(Status.INTERNAL_ERROR.statusCode, achievementId)
            }
        }
    }

    override fun incrementAchievement(callbacks: IGamesCallbacks?, achievementId: String, numSteps: Int, windowToken: IBinder?, extraArgs: Bundle?) {
        Log.d(TAG, "Method: incrementAchievement($achievementId, $numSteps, $windowToken, $extraArgs) Called")
        lifecycleScope.launchWhenStarted {
            runCatching {
                val authResponse = withContext(Dispatchers.IO) {
                    AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE).apply { isPermitted = true }.requestAuth(true)
                }
                var oauthToken: String? = null
                if (authResponse.auth?.let { oauthToken = it } == null) {
                    throw RuntimeException("oauthToken is null")
                }
                AchievementsApiClient.incrementAchievement(context, oauthToken!!, achievementId, numSteps)
                callbacks?.onAchievementUpdated(Status.SUCCESS.statusCode, achievementId)
            }.onFailure {
                Log.d(TAG, "incrementAchievement: error", it)
                callbacks?.onAchievementUpdated(Status.INTERNAL_ERROR.statusCode, achievementId)
            }
        }
    }

    override fun loadGame(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadGame")
    }

    override fun loadInvitations(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadInvitations")
    }

    override fun declineInvitation(invitationId: String?, invitationType: Int) {
        Log.d(TAG, "Not yet implemented: declineInvitation($invitationId, $invitationType)")
    }

    override fun dismissInvitation(invitationId: String?, invitationType: Int) {
        Log.d(TAG, "Not yet implemented: dismissInvitation($invitationId, $invitationType)")
    }

    override fun createRoom(
        callbacks: IGamesCallbacks?,
        processBinder: IBinder?,
        variant: Int,
        invitedPlayerIds: Array<out String>?,
        autoMatchCriteria: Bundle?,
        enableSockets: Boolean,
        clientId: Long
    ) {
        Log.d(TAG, "Not yet implemented: createRoom($variant, $invitedPlayerIds, $autoMatchCriteria, $enableSockets, $clientId)")
    }

    override fun joinRoom(callbacks: IGamesCallbacks?, processBinder: IBinder?, matchId: String?, enableSockets: Boolean, clientId: Long) {
        Log.d(TAG, "Not yet implemented: joinRoom($matchId, $enableSockets, $clientId)")
    }

    override fun leaveRoom(callbacks: IGamesCallbacks?, matchId: String?) {
        Log.d(TAG, "Not yet implemented: leaveRoom($matchId)")
    }

    override fun sendReliableMessage(callbacks: IGamesCallbacks?, messageData: ByteArray?, matchId: String?, recipientParticipantId: String?): Int {
        Log.d(TAG, "Not yet implemented: sendReliableMessage($messageData, $matchId, $recipientParticipantId)")
        return 0
    }

    override fun sendUnreliableMessage(messageData: ByteArray?, matchId: String?, recipientParticipantIds: Array<out String>?): Int {
        Log.d(TAG, "Not yet implemented: sendUnreliableMessage($messageData, $matchId, $recipientParticipantIds)")
        return 0
    }

    override fun createSocketConnection(participantId: String?): String? {
        Log.d(TAG, "Not yet implemented: createSocketConnection($participantId)")
        return null
    }

    override fun clearNotifications(notificationTypes: Int) {
        Log.d(TAG, "Not yet implemented: clearNotifications($notificationTypes)")
    }

    override fun loadLeaderboardsFirstParty(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadLeaderboardsFirstParty($gameId)")
    }

    override fun loadLeaderboardFirstParty(callbacks: IGamesCallbacks?, gameId: String?, leaderboardId: String?) {
        Log.d(TAG, "Not yet implemented: loadLeaderboardFirstParty($gameId, $leaderboardId)")
    }

    override fun loadTopScoresFirstParty(
        callbacks: IGamesCallbacks?,
        gameId: String?,
        leaderboardId: String?,
        span: Int,
        leaderboardCollection: Int,
        maxResults: Int,
        forceReload: Boolean
    ) {
        Log.d(TAG, "Not yet implemented: loadTopScoresFirstParty($gameId, $leaderboardId, $span, $leaderboardCollection, $maxResults, $forceReload)")
    }

    override fun loadPlayerCenteredScoresFirstParty(
        callbacks: IGamesCallbacks?,
        gameId: String?,
        leaderboardId: String?,
        span: Int,
        leaderboardCollection: Int,
        maxResults: Int,
        forceReload: Boolean
    ) {
        Log.d(TAG, "Not yet implemented: loadPlayerCenteredScoresFirstParty($gameId, $leaderboardId, $span, $leaderboardCollection, $maxResults, $forceReload)")
    }

    override fun loadAchievementsFirstParty(callbacks: IGamesCallbacks?, playerId: String?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadAchievementsFirstParty($playerId, $gameId)")
    }

    override fun loadGameFirstParty(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadGameFirstParty($gameId)")
    }

    override fun loadGameInstancesFirstParty(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadGameInstancesFirstParty($gameId)")
    }

    override fun loadGameCollectionFirstParty(
        callbacks: IGamesCallbacks?,
        pageSize: Int,
        collectionType: Int,
        expandCachedData: Boolean,
        forceReload: Boolean
    ) {
        Log.d(TAG, "Not yet implemented: loadGameCollectionFirstParty($pageSize, $collectionType, $expandCachedData, $forceReload)")
    }

    override fun loadRecentlyPlayedGamesFirstParty(
        callbacks: IGamesCallbacks?,
        externalPlayerId: String?,
        pageSize: Int,
        expandCachedData: Boolean,
        forceReload: Boolean
    ) {
        Log.d(TAG, "Not yet implemented: loadRecentlyPlayedGamesFirstParty($externalPlayerId, $pageSize, $expandCachedData, $forceReload)")
    }

    override fun loadInvitablePlayersFirstParty(callbacks: IGamesCallbacks?, pageSize: Int, expandCachedData: Boolean, forceReload: Boolean) {
        Log.d(TAG, "Not yet implemented: loadInvitablePlayersFirstParty($pageSize, $expandCachedData, $forceReload)")
    }

    override fun loadRecentPlayersFirstParty(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadRecentPlayersFirstParty")
    }

    override fun loadCircledPlayersFirstParty(callbacks: IGamesCallbacks?, pageSize: Int, expandCachedData: Boolean, forceReload: Boolean) {
        Log.d(TAG, "Not yet implemented: loadCircledPlayersFirstParty($pageSize, $expandCachedData, $forceReload)")
    }

    override fun loadSuggestedPlayersFirstParty(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadSuggestedPlayersFirstParty")
    }

    override fun dismissPlayerSuggestionFirstParty(playerIdToDismiss: String?) {
        Log.d(TAG, "Not yet implemented: dismissPlayerSuggestionFirstParty($playerIdToDismiss)")
    }

    override fun declineInvitationFirstParty(gameId: String?, invitationId: String?, invitationType: Int) {
        Log.d(TAG, "Not yet implemented: declineInvitationFirstParty($gameId, $invitationId, $invitationType)")
    }

    override fun loadInvitationsFirstParty(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: loadInvitationsFirstParty($gameId)")
    }

    override fun registerWaitingRoomListenerRestricted(callbacks: IGamesCallbacks?, roomId: String?): Int {
        Log.d(TAG, "Not yet implemented: registerWaitingRoomListenerRestricted($roomId)")
        return 0
    }

    override fun setGameMuteStatusInternal(callbacks: IGamesCallbacks?, gameId: String?, muted: Boolean) {
        Log.d(TAG, "Not yet implemented: setGameMuteStatusInternal($gameId, $muted)")
    }

    override fun clearNotificationsFirstParty(gameId: String?, notificationTypes: Int) {
        Log.d(TAG, "Not yet implemented: clearNotificationsFirstParty($gameId, $notificationTypes)")
    }

    override fun loadNotifyAclInternal(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadNotifyAclInternal")
    }

    override fun updateNotifyAclInternal(callbacks: IGamesCallbacks?, aclData: String?) {
        Log.d(TAG, "Not yet implemented: updateNotifyAclInternal($aclData)")
    }

    override fun registerInvitationListener(callbacks: IGamesCallbacks?, clientId: Long) {
        Log.d(TAG, "Not yet implemented: registerInvitationListener($clientId)")
    }

    override fun unregisterInvitationListener(clientId: Long) {
        Log.d(TAG, "Not yet implemented: unregisterInvitationListener($clientId)")
    }

    override fun unregisterWaitingRoomListenerRestricted(roomId: String?): Int {
        Log.d(TAG, "Not yet implemented: unregisterWaitingRoomListenerRestricted($roomId)")
        return 0
    }

    override fun isGameMutedInternal(callbacks: IGamesCallbacks?, gameId: String?) {
        Log.d(TAG, "Not yet implemented: isGameMutedInternal($gameId)")
    }

    override fun loadContactSettingsInternal(callbacks: IGamesCallbacks?) {
        Log.d(TAG, "Not yet implemented: loadContactSettingsInternal")
    }

    override fun updateContactSettingsInternal(callbacks: IGamesCallbacks?, enableMobileNotifications: Boolean) {
        Log.d(TAG, "Not yet implemented: updateContactSettingsInternal($enableMobileNotifications)")
    }

    override fun getSelectedAccountForGameFirstParty(gamePackageName: String?): String? {
        Log.d(TAG, "Not yet implemented: getSelectedAccountForGameFirstParty($gamePackageName)")
        return null
    }

    override fun updateSelectedAccountForGameFirstParty(gamePackageName: String?, accountName: String?) {
        Log.d(TAG, "Not yet implemented: updateSelectedAccountForGameFirstParty($gamePackageName, $accountName)")
    }

    override fun getGamesContentUriRestricted(gameId: String?): Uri? {
        Log.d(TAG, "Not yet implemented: getGamesContentUriRestricted($gameId)")
        return null
    }

    override fun shouldUseNewPlayerNotificationsFirstParty(): Boolean {
        Log.d(TAG, "Not yet implemented: shouldUseNewPlayerNotificationsFirstParty")
        return false
    }

    override fun setUseNewPlayerNotificationsFirstParty(newPlayerStyle: Boolean) {
        Log.d(TAG, "Not yet implemented: setUseNewPlayerNotificationsFirstParty($newPlayerStyle)")
    }

    override fun searchForPlayersFirstParty(callbacks: IGamesCallbacks?, query: String?, pageSize: Int, expandCachedData: Boolean, forceReload: Boolean) {
        Log.d(TAG, "Not yet implemented: searchForPlayersFirstParty($query, $pageSize, $expandCachedData, $forceReload)")
    }

    override fun getCurrentGame(): DataHolder? {
        Log.d(TAG, "Not yet implemented: getCurrentGame")
        return null
    }

    private suspend fun <T> forEachAchievement(
        loadPage: suspend (String?) -> AchievementDefinitionsListResponse<T>,
        consume: (T) -> Unit
    ) {
        val seen = mutableSetOf<String>()
        var page: String? = null
        while (true) {
            val response = loadPage(page)
            response.items.forEach(consume)
            val next = response.nextPageToken?.takeIf { it.isNotBlank() } ?: return
            check(seen.add(next)) { "Repeated achievement page" }
            page = next
        }
    }

    override fun loadAchievementsV2(callbacks: IGamesCallbacks?, forceReload: Boolean) {
        if (callbacks == null) return
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                currentCoroutineContext().ensureActive()
                val token = gamesToken()
                val progress = mutableMapOf<String, PlayerAchievement>()
                forEachAchievement({ AchievementsApiClient.requestPlayerAllAchievements(context, token, it) }) { item ->
                    item.id?.let { progress[it] = item }
                }

                val achievementColumns = listOf(
                    "external_achievement_id", "external_game_id", "type", "name", "description",
                    "definition_xp_value", "state", "last_updated_timestamp", "current_steps", "total_steps",
                    "formatted_current_steps", "formatted_total_steps", "revealed_icon_image_uri",
                    "revealed_icon_image_url", "unlocked_icon_image_uri", "unlocked_icon_image_url"
                )
                val columns = (achievementColumns + PlayerColumns.CURRENT_PLAYER_COLUMNS).distinct().toTypedArray()
                val builder = DataHolder.builder(columns)
                // withRow copies ContentValues. Reuse the common player and game fields for this page set.
                val row = (player as? PlayerEntity)?.toContentValues() ?: ContentValues()
                row.put("external_game_id", gameAppId())
                forEachAchievement({ AchievementsApiClient.requestGameAllAchievements(context, token, it) }) { definition ->
                    val state = progress[definition.id]
                    row.put("external_achievement_id", definition.id)
                    row.put("type", definition.achievementType)
                    row.put("name", definition.name)
                    row.put("description", definition.description)
                    row.put("definition_xp_value", definition.experiencePoints.toLongOrNull() ?: 0L)
                    row.put("state", state?.let { getAchievementState(it.achievementState) } ?: definition.initialState)
                    row.put("last_updated_timestamp", state?.lastUpdatedTimestamp?.toLongOrNull() ?: 0L)
                    row.put("current_steps", state?.currentSteps ?: 0)
                    row.put("total_steps", definition.totalSteps)
                    row.put("formatted_current_steps", state?.formattedCurrentStepsString)
                    row.put("formatted_total_steps", definition.formattedTotalSteps)
                    row.put("revealed_icon_image_uri", definition.revealedIconUrl)
                    row.put("revealed_icon_image_url", definition.revealedIconUrl)
                    row.put("unlocked_icon_image_uri", definition.unlockedIconUrl)
                    row.put("unlocked_icon_image_url", definition.unlockedIconUrl)
                    builder.withRow(row)
                }
                builder.build(GamesStatusCodes.OK.code)
            } catch (e: Exception) {
                val status = e.gamesFailure()
                Log.w(TAG, "Achievement load failed: $status")
                DataHolder.empty(status.code)
            }
            deliver(result, callbacks::onAchievementsLoaded)
        }
    }

    override fun submitLeaderboardScore(callbacks: IGamesCallbacks?, leaderboardId: String?, score: Long, scoreTag: String?) {
        submitScoreInternal(callbacks, leaderboardId, score, scoreTag)
    }

    override fun setAchievementSteps(callbacks: IGamesCallbacks?, achievementId: String, numSteps: Int, windowToken: IBinder?, extras: Bundle?) {
        Log.d(TAG, "Method setAchievementSteps($achievementId, $numSteps, $windowToken, $extras) called")
        lifecycleScope.launchWhenStarted {
            runCatching {
                val authResponse = withContext(Dispatchers.IO) {
                    AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE).apply { isPermitted = true }.requestAuth(true)
                }
                var oauthToken: String? = null
                if (authResponse.auth?.let { oauthToken = it } == null) {
                    throw RuntimeException("oauthToken is null")
                }
                AchievementsApiClient.setStepsAtLeast(context, oauthToken!!, achievementId, numSteps)
                callbacks?.onAchievementUpdated(Status.SUCCESS.statusCode, achievementId)
            }.onFailure {
                Log.d(TAG, "setAchievementSteps: error", it)
                callbacks?.onAchievementUpdated(Status.INTERNAL_ERROR.statusCode, achievementId)
            }
        }
    }

    private fun getGamesIntent(action: String, block: Intent.() -> Unit = {}) = Intent(action).apply {
        // Jump to internal page implementation
        setPackage(Constants.GMS_PACKAGE_NAME)
        putExtra(EXTRA_ACCOUNT_KEY, Integer.toHexString(account.name.hashCode()))
        putExtra(EXTRA_GAME_PACKAGE_NAME, packageName)
        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        block()
    }

    override fun getAllLeaderboardsIntent(): Intent = getGamesIntent(ACTION_VIEW_LEADERBOARDS)

    override fun getAchievementsIntent(): Intent = getGamesIntent(ACTION_VIEW_ACHIEVEMENTS)

    override fun getPlayerSearchIntent(): Intent = getGamesIntent(ACTION_PLAYER_SEARCH)

    override fun getSelectSnapshotIntent(
        title: String?,
        allowAddButton: Boolean,
        allowDelete: Boolean,
        maxSnapshots: Int
    ): Intent {
        Log.d(TAG, "Method getSelectSnapshotIntent($title, $allowAddButton, $allowDelete, $maxSnapshots) called")
        return getGamesIntent(ACTION_VIEW_SNAPSHOTS) {
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_ALLOW_CREATE_SNAPSHOT, allowAddButton)
            putExtra(EXTRA_ALLOW_DELETE_SNAPSHOT, allowDelete)
            putExtra(EXTRA_MAX_SNAPSHOTS, maxSnapshots)
        }
    }

    override fun loadSnapshots(callbacks: IGamesCallbacks?, forceReload: Boolean) {
        Log.d(TAG, "Method loadSnapshots(forceReload:$forceReload) called")
    }

    override fun commitSnapshot(
        callbacks: IGamesCallbacks?,
        str: String?,
        change: SnapshotMetadataChangeEntity?,
        contents: Contents?
    ) {
        Log.d(TAG, "Method commitSnapshot(str:$str, change:$change, dvd:$contents)")
        lifecycleScope.launchWhenStarted {
            if (change != null && contents?.parcelFileDescriptor != null) {
                runCatching {
                    val authResponse = withContext(Dispatchers.IO) {
                        AuthManager(context, account.name, packageName, "$SERVICE_GAMES_LITE ${Scopes.DRIVE_APPFOLDER}").apply { isPermitted = true }.requestAuth(true)
                    }
                    var oauthToken: String? = null
                    if (authResponse.auth?.let { oauthToken = it } == null) {
                        throw RuntimeException("oauthToken is null")
                    }
                    val result = SnapshotsDataClient.get(context).commitSnapshot(oauthToken!!, saveName, change, contents, maxCoverImageSize)
                    if (result == true) {
                        callbacks?.commitSnapshotResult(DataHolder.empty(GamesStatusCodes.OK.code))
                    } else {
                        callbacks?.commitSnapshotResult(DataHolder.empty(GamesStatusCodes.SNAPSHOT_COMMIT_FAILED.code))
                    }
                }.onFailure {
                    Log.w(TAG, "commitSnapshot: error", it)
                    callbacks?.commitSnapshotResult(DataHolder.empty(GamesStatusCodes.SNAPSHOT_COMMIT_FAILED.code))
                }
            } else {
                callbacks?.commitSnapshotResult(DataHolder.empty(GamesStatusCodes.SNAPSHOT_COMMIT_FAILED.code))
            }
        }
    }

    // GameStatsClient player events are separate from the legacy EventsClient counters.
    private val playerEvents by lazy {
        PlayerGameEvents(lifecycleScope, packageName) { body ->
            val id = requireNotNull(player.playerId).also { require(it.isNotBlank()) }
            val manager = AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE)
            check(manager.isPermitted || AuthPrefs.isTrustGooglePermitted(context)) { "Games grant required" }
            val authorization = checkNotNull(manager.requestAuth(true).auth) { "Games authorization unavailable" }
            requestGamesInfo(context, com.android.volley.Request.Method.POST, authorization,
                "https://games.googleapis.com/games/v1/players/" + android.net.Uri.encode(id) + "/gameStats:batchRecordEvents",
                null, body)
        }
    }

    override fun recordPlayerGameEvent(event: PlayerGameEvent) {
        recordPlayerGameEvents(listOf(event))
    }

    override fun recordPlayerGameEvents(events: List<PlayerGameEvent>) {
        check(PackageUtils.getAndCheckCallingPackageWithoutSpoofing(context, packageName) == packageName)
        playerEvents.record(events)
    }

    override fun requestPlayerGameEventsUpload() {
        check(PackageUtils.getAndCheckCallingPackageWithoutSpoofing(context, packageName) == packageName)
        playerEvents.requestUpload()
    }

    override fun loadEvents(callbacks: IGamesCallbacks?, forceReload: Boolean) {
        Log.d(TAG, "Not yet implemented: loadEvents($forceReload)")
    }

    override fun incrementEvent(eventId: String?, incrementAmount: Int) {
        Log.d(TAG, "Not yet implemented: incrementEvent($eventId, $incrementAmount)")
    }

    override fun discardAndCloseSnapshot(contents: Contents?) {
        Log.d(TAG, "discardAndCloseSnapshot: $contents")
    }

    override fun loadEventsById(callbacks: IGamesCallbacks?, forceReload: Boolean, eventsIds: Array<out String>?) {
        Log.d(TAG, "Not yet implemented: loadEventsById($forceReload, $eventsIds)")
    }

    override fun getMaxDataSize(): Int {
        Log.d(TAG, "getMaxDataSize: ")
        return 3 * 1024 * 1024
    }

    override fun getMaxCoverImageSize(): Int {
        Log.d(TAG, "getMaxCoverImageSize: ")
        return 800 * 1024
    }

    override fun resolveSnapshotHead(callbacks: IGamesCallbacks, saveName: String?, i: Int) {
        Log.d(TAG, "Method resolveSnapshotHead $saveName, $i")
        if (TextUtils.isEmpty(saveName)) {
            Log.w(TAG, "resolveSnapshotHead: Must provide a non empty fileName!")
            return
        }
        if (!pattern.matcher(saveName).matches()) {
            Log.w(TAG, "resolveSnapshotHead: Must provide a valid file name!")
            return
        }
        val driveId = DriveId(null, 30, 0, DriveId.RESOURCE_TYPE_FILE)
        val file = File.createTempFile("blob", ".tmp", context.filesDir)
        this.saveName = saveName
        lifecycleScope.launchWhenStarted {
            runCatching {
                val authResponse = withContext(Dispatchers.IO) {
                    AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE).apply { isPermitted = true }.requestAuth(true)
                }
                var oauthToken: String? = null
                if (authResponse.auth?.let { oauthToken = it } == null) {
                    throw RuntimeException("oauthToken is null")
                }
                val resolveSnapshotHeadRequest = ResolveSnapshotHeadRequest.Builder().apply {
                    this.snapshotName = saveName
                    unknownFileInt2 = 5
                    unknownFileInt3 = 3
                }.build()
                val resolveSnapshotHeadResponse = SnapshotsDataClient.get(context).resolveSnapshotHead(oauthToken!!, resolveSnapshotHeadRequest)
                val contentUrl = resolveSnapshotHeadResponse?.snapshotMetadata?.snapshot?.snapshotContentInfo?.url
                if (contentUrl != null) {
                    val contentByteArray = SnapshotsDataClient.get(context).getDataFromDrive(oauthToken!!, contentUrl)
                    val fileOutputStream = FileOutputStream(file)
                    fileOutputStream.write(contentByteArray)
                }
                val columns = PlayerColumns.CURRENT_PLAYER_COLUMNS.toTypedArray() +
                        GameColumns.CURRENT_GAME_COLUMNS.toTypedArray() +
                        SnapshotColumns.CURRENT_GAME_COLUMNS.toTypedArray()
                val player = player
                val dataHolder = if (player is PlayerEntity) {
                    DataHolder.builder(columns)
                        .withRow(player.toContentValues()).build(CommonStatusCodes.SUCCESS)
                } else {
                    DataHolder.builder(columns).build(CommonStatusCodes.SIGN_IN_REQUIRED)
                }
                callbacks.onResolveSnapshotHead(dataHolder, Contents(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE), 1, ParcelFileDescriptor.MODE_READ_WRITE, driveId, true, null))
            }.onFailure {
                callbacks.onResolveSnapshotHead(DataHolder.empty(GamesStatusCodes.SNAPSHOT_COMMIT_FAILED.code), null)
            }
        }
    }

    override fun registerEventClient(callback: IGamesClient?, clientId: Long) {
        Log.d(TAG, "Not yet implemented: registerEventClient($clientId)")
    }

    private fun getCompareProfileIntent(playerId: String, block: Intent.() -> Unit = {}): Intent = getGamesIntent(ACTION_VIEW_PROFILE) {
        putExtra(EXTRA_IS_SELF, playerId == currentPlayerId)
        putExtra(EXTRA_ACCOUNT, currentAccount)
        block()
    }

    override fun getCompareProfileIntentForPlayer(player: PlayerEntity): Intent = getCompareProfileIntent(player.playerId) {
        putExtra(EXTRA_PLAYER, player)
    }

    override fun loadPlayerStats(callbacks: IGamesCallbacks?, forceReload: Boolean) {
        Log.d(TAG, "Not yet implemented: loadPlayerStats($forceReload)")
    }

    override fun getLeaderboardsScoresIntent(leaderboardId: String?, timeSpan: Int, collection: Int): Intent {
        Log.d(TAG, "Method getLeaderboardsScoresIntent Called: timeSpan:$timeSpan collection:$collection")
        return getGamesIntent(ACTION_VIEW_LEADERBOARDS_SCORES) {
            putExtra(EXTRA_LEADERBOARD_ID, leaderboardId)
            putExtra(EXTRA_LEADERBOARD_TIME_SPAN, timeSpan)
            putExtra(EXTRA_LEADERBOARD_COLLECTION, collection)
        }
    }

    override fun getCurrentAccount(): Account? {
        Log.d(TAG, "Not yet implemented: getCurrentAccount")
        return account
    }

    override fun isTelevision(): Boolean {
        Log.d(TAG, "Not yet implemented: isTelevision")
        return false
    }

    override fun getCompareProfileIntentWithAlternativeNameHints(
        otherPlayerId: String,
        otherPlayerInGameName: String?,
        currentPlayerInGameName: String?
    ): Intent = getCompareProfileIntent(otherPlayerId) {
        putExtra(EXTRA_PLAYER_ID, otherPlayerId)
        putExtra(EXTRA_OTHER_PLAYER_IN_GAME_NAME, otherPlayerInGameName)
        putExtra(EXTRA_SELF_IN_GAME_NAME, currentPlayerInGameName)
    }

    override fun requestServerSideAccess(callbacks: IGamesCallbacks, serverClientId: String, forceRefreshToken: Boolean) {
        Log.d(TAG, "requestServerSideAccess: $serverClientId $forceRefreshToken")
        requestServerAuthCode(serverClientId, forceRefreshToken, emptyList()) { status, auth, _ ->
            callbacks.onServerAuthCode(status, auth)
        }
    }

    override fun requestServerSideAccessForScopes(callbacks: IGamesCallbacks, serverClientId: String, forceRefreshToken: Boolean, scopes: List<String>?) {
        val requestedScopes = scopes.orEmpty()
        Log.d(TAG, "requestServerSideAccessForScopes: $serverClientId $forceRefreshToken ${requestedScopes.joinToString(" ")}")
        requestServerAuthCode(serverClientId, forceRefreshToken, requestedScopes) { status, auth, grantedScopes ->
            callbacks.onServerAuthCodeWithScopes(status, auth, grantedScopes)
        }
    }

    private fun requestServerAuthCode(serverClientId: String, forceRefreshToken: Boolean, scopes: List<String>, onResult: (Status, String?, List<String>) -> Unit) {
        lifecycleScope.launchWhenStarted {
            try {
                val options = GoogleSignInOptions.Builder().apply {
                    requestScopes(Scope(Scopes.GAMES_LITE))
                    scopes.forEach { requestScopes(Scope(it)) }
                    requestServerAuthCode(serverClientId, forceRefreshToken)
                }.build()
                val response = getServerAuthTokenManager(context, packageName, options, account)?.let {
                    it.isPermitted = true
                    withContext(Dispatchers.IO) { it.requestAuthWithBackgroundResolution(true) }
                }
                val auth = response?.auth
                Log.d(TAG, "requestServerAuthCode result: auth=${auth != null} grantedScopes=${response?.grantedScopes} issueAdvice=${response?.issueAdvice}")
                onResult(Status(if (auth != null) CommonStatusCodes.SUCCESS else CommonStatusCodes.SIGN_IN_REQUIRED), auth, if (auth != null) scopes else emptyList())
            } catch (e: Exception) {
                Log.w(TAG, e)
                runCatching { onResult(Status(CommonStatusCodes.INTERNAL_ERROR), null, emptyList()) }
            }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
