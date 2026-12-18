/*
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.games.utils

import android.content.Context
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import com.google.android.gms.R
import com.google.android.gms.common.images.ImageManager
import com.google.android.gms.common.internal.BinderWrapper
import org.microg.gms.common.Constants

internal data class GamesPopup(val token: IBinder, val gravity: Int)

/** Accept the SDK's wire keys and the renamed companion aliases. */
internal fun gamesPopup(extras: Bundle?, token: IBinder? = null): GamesPopup? {
    val options = extras?.let { Bundle(it).apply { classLoader = BinderWrapper::class.java.classLoader } } ?: Bundle()
    fun key(name: String): String {
        val standard = "com.google.android.gms.games.key.$name"
        return if (options.containsKey(standard)) standard else "${Constants.GMS_PACKAGE_NAME}.games.key.$name"
    }
    if (options.getBoolean(key("skipWelcomePopup")) || options.getBoolean(key("isHeadless"))) return null
    if (token == null && !options.getBoolean(key("showConnectingPopup"))) return null
    val parent = token ?: options.getParcelable<BinderWrapper>(key("popupWindowToken"))?.binder ?: return null
    val defaultGravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
    val gravity = options.getInt(key("connectingPopupGravity"), defaultGravity)
    return GamesPopup(parent, if (gravity == Gravity.NO_GRAVITY) defaultGravity else gravity)
}

/** A short welcome attached to the authenticated game's window. No system overlay permission. */
class AccountPromptManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private data class Prompt(val owner: String, val token: IBinder, val view: View, val windows: WindowManager)
    private var current: Prompt? = null
    private val dismiss = Runnable { removeOnMain() }

    companion object {
        private const val TAG = "AccountPromptManager"
        @Volatile private var instance: AccountPromptManager? = null

        fun getInstance(context: Context): AccountPromptManager = instance ?: synchronized(this) {
            instance ?: AccountPromptManager(context).also { instance = it }
        }
    }

    fun show(owner: String, parentToken: IBinder, username: String, avatarUrl: String?, popupGravity: Int) {
        if (username.isBlank()) return
        handler.post {
            if (current?.let { it.owner == owner && it.token == parentToken } == true || !parentToken.isBinderAlive) return@post
            removeOnMain()
            try {
                val context = ContextThemeWrapper(appContext, R.style.Theme_App)
                val view = LayoutInflater.from(context).inflate(R.layout.item_view_game_account_prompt, null)
                val windows = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = context.resources.displayMetrics.density
                view.visibility = View.VISIBLE
                view.findViewById<View>(R.id.game_logo).visibility = View.GONE
                view.findViewById<View>(R.id.account_info_container).visibility = View.VISIBLE
                view.findViewById<TextView>(R.id.player_name).apply {
                    text = context.getString(R.string.games_popup_signin_welcome, username)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = (context.resources.displayMetrics.widthPixels - 128 * density).toInt().coerceAtLeast(0)
                }
                val avatar = view.findViewById<ImageView>(R.id.player_avatar)
                avatar.setImageResource(R.drawable.ic_gamepad)
                if (!avatarUrl.isNullOrBlank()) ImageManager.create(context).loadImage(avatarUrl, avatar)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    token = parentToken
                    gravity = popupGravity
                    y = (16 * density).toInt()
                    title = "MicroG Play Games"
                }
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) {
                        if (current?.view === v) {
                            current = null
                            handler.removeCallbacks(dismiss)
                        }
                    }
                })
                windows.addView(view, params)
                current = Prompt(owner, parentToken, view, windows)
                view.alpha = 0f
                view.animate().alpha(1f).setDuration(180).start()
                handler.postDelayed(dismiss, 4000)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Welcome window unavailable (${e.javaClass.simpleName})")
                removeOnMain()
            }
        }
    }

    fun remove(owner: String) {
        handler.post { if (current?.owner == owner) removeOnMain() }
    }

    private fun removeOnMain() {
        handler.removeCallbacks(dismiss)
        val prompt = current ?: return
        current = null
        prompt.view.animate().cancel()
        runCatching { prompt.windows.removeViewImmediate(prompt.view) }
    }
}
