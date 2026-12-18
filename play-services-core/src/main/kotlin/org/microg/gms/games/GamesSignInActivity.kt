/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.games

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.PendingIntentCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.internal.SignInConfiguration
import com.google.android.gms.common.api.Scope
import com.google.android.gms.common.api.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.signin.AuthSignInActivity
import java.util.UUID

private const val TAG = "GamesSignIn"

private const val WAITING_FOR_ACCOUNT = "waitingForAccount"

internal fun gamesSignInResolution(context: Context, game: String, account: Account?, scopes: Array<out Scope>): PendingIntent {
    val intent = Intent(context, GamesSignInActivity::class.java).apply {
        // Games and Games Connect can request different accounts or scopes concurrently.
        // Extras alone do not distinguish PendingIntents.
        data = Uri.fromParts("microg-games-request", UUID.randomUUID().toString(), null)
        putExtra(EXTRA_GAME_PACKAGE_NAME, game)
        putExtra(EXTRA_ACCOUNT, account)
        putExtra(EXTRA_SCOPES, scopes)
    }
    return checkNotNull(PendingIntentCompat.getActivity(context, 0, intent, PendingIntent.FLAG_ONE_SHOT, false))
}

internal fun gamesSignInAccount(resultCode: Int, data: Intent?): Account? {
    if (resultCode != Activity.RESULT_OK || data == null) return null
    data.setExtrasClassLoader(GoogleSignInAccount::class.java.classLoader)
    val status = IntentCompat.getParcelableExtra(data, AuthConstants.GOOGLE_SIGN_IN_STATUS, Status::class.java)
    if (status?.isSuccess != true) return null
    return IntentCompat.getParcelableExtra(data, AuthConstants.GOOGLE_SIGN_IN_ACCOUNT, GoogleSignInAccount::class.java)?.account
}

class GamesSignInActivity : AppCompatActivity() {
    private var awaitingAccount = false
    private val chooseAccount = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        awaitingAccount = false
        lifecycleScope.launch {
            try {
                val selected = gamesSignInAccount(result.resultCode, result.data) ?: return@launch finish()
                signIn(selected)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Games sign-in failed (${e.javaClass.simpleName})")
                finish()
            }
        }
    }

    val gamePackageName: String?
        get() = intent?.getStringExtra(EXTRA_GAME_PACKAGE_NAME)
    val account: Account?
        get() = IntentCompat.getParcelableExtra(intent, EXTRA_ACCOUNT, Account::class.java)
    val popupGravity: Int
        get() = intent?.getIntExtra(EXTRA_POPUP_GRAVITY, Gravity.TOP or Gravity.CENTER_HORIZONTAL) ?: (Gravity.TOP or Gravity.CENTER_HORIZONTAL)
    val scopes: List<Scope>
        get() = IntentCompat.getParcelableArrayExtra(intent, EXTRA_SCOPES, Scope::class.java)?.filterIsInstance<Scope>().orEmpty().realScopes

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val game = gamePackageName ?: return finish()
        val caller = callingActivity?.packageName
        if (caller != game && caller != packageName) return finish()

        window.setGravity(popupGravity)
        if (savedInstanceState != null) {
            // Android restores a pending result. Never replay a completed choice.
            awaitingAccount = savedInstanceState.getBoolean(WAITING_FOR_ACCOUNT)
            if (!awaitingAccount) finish()
            return
        }
        val options = GoogleSignInOptions.Builder()
        for (scope in scopes) options.requestScopes(scope)
        account?.name?.takeIf { it != AuthConstants.DEFAULT_ACCOUNT }?.let { options.setAccountName(it) }
        awaitingAccount = true
        chooseAccount.launch(Intent(this, AuthSignInActivity::class.java).apply {
            putExtra("config", SignInConfiguration(game, options.build()))
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(WAITING_FOR_ACCOUNT, awaitingAccount)
        super.onSaveInstanceState(outState)
    }

    private suspend fun signIn(account: Account) {
        val game = gamePackageName ?: return finish()
        if (!performGamesSignIn(this, game, account, permitted = true, scopes = scopes)) return finish()
        if (GameProfileSettings.getAllowUploadGamePlayed(this)) {
            runCatching { notifyGamePlayed(this, game, account) }
                .onFailure { if (it is CancellationException) throw it }
        }
        GamesConfigurationService.setDefaultAccount(this, game, account)
        setResult(RESULT_OK, Intent().apply {
            putExtra(EXTRA_ACCOUNT, account)
        })
        finish()
    }

}
