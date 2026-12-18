/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.games

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.os.Parcel
import android.util.Log
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.Scopes
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.games.internal.connect.GamesSignInRequest
import com.google.android.gms.games.internal.connect.GamesSignInResponse
import com.google.android.gms.games.internal.connect.IGamesConnectCallbacks
import com.google.android.gms.games.internal.connect.IGamesConnectService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthPrefs
import org.microg.gms.auth.signin.checkAccountAuthStatus
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues
import java.util.UUID

private const val TAG = "GamesConnectService"

class GamesConnectService : BaseService(TAG, GmsService.GAMES) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            GamesConnectServiceImpl(this, lifecycle, packageName),
            ConnectionInfo()
        )
    }
}

class GamesConnectServiceImpl(val context: Context, override val lifecycle: Lifecycle, val packageName: String) : IGamesConnectService.Stub(), LifecycleOwner {

    override fun signIn(callback: IGamesConnectCallbacks?, request: GamesSignInRequest?) {
        if (callback == null) return
        lifecycleScope.launch {
            val status = try {
                signInStatus(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Games sign-in resolution failed (${e.javaClass.simpleName})")
                Status.INTERNAL_ERROR
            }
            val response = if (status.isSuccess) {
                GamesSignInResponse().apply { gameRunToken = UUID.randomUUID().toString() }
            } else null
            runCatching { callback.onSignIn(status, response) }
                .onFailure { Log.w(TAG, "Games sign-in callback failed") }
        }
    }

    private suspend fun signInStatus(request: GamesSignInRequest?): Status {
        if (request == null) return Status(CommonStatusCodes.DEVELOPER_ERROR)
        val choice = request.previousStepResolutionResult
        val selected = if (choice == null) {
            GamesConfigurationService.getDefaultAccount(context, packageName)
        } else {
            // A dismissed picker must never turn into sign-in with the default account.
            val data = choice.resultData ?: return Status.CANCELED
            IntentCompat.getParcelableExtra(data, EXTRA_ACCOUNT, Account::class.java) ?: return Status.CANCELED
        }
        if (selected != null && selected.type != AuthConstants.DEFAULT_ACCOUNT_TYPE) {
            return Status(CommonStatusCodes.INVALID_ACCOUNT)
        }
        val automatic = request.signInType == 1
        val signedIn = try {
            val account = selected ?: if (automatic) automaticAccount() else null
            account != null && signInIfPermitted(account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Automatic Games sign-in failed (${e.javaClass.simpleName})")
            false
        }
        if (signedIn) return Status.SUCCESS
        if (!automatic && request.signInType != 0) return Status(CommonStatusCodes.SIGN_IN_REQUIRED)
        val resolution = gamesSignInResolution(context, packageName, selected, arrayOf(Scope(Scopes.GAMES_LITE)))
        return Status(CommonStatusCodes.SIGN_IN_REQUIRED, null, resolution)
    }

    private suspend fun automaticAccount(): Account? {
        if (GamesConfigurationService.loadPlayedGames(context)?.contains(packageName) == true) return null
        GamesConfigurationService.getDefaultAccount(context, GAMES_PACKAGE_NAME)?.let { return it }
        val scopes = listOf(Scope(Scopes.GAMES_LITE))
        return AccountManager.get(context).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
            .firstOrNull { checkAccountAuthStatus(context, packageName, scopes, it) }
    }

    private suspend fun signInIfPermitted(account: Account): Boolean {
        val authManager = AuthManager(context, account.name, packageName, SERVICE_GAMES_LITE)
        if (!authManager.isPermitted && !AuthPrefs.isTrustGooglePermitted(context)) return false
        if (!performGamesSignIn(context, packageName, account)) return false
        GamesConfigurationService.setDefaultAccount(context, packageName, account)
        return true
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
