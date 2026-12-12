// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.games

import android.os.SystemClock
import android.util.Log
import com.android.volley.VolleyError
import com.google.android.gms.games.playergameevent.PlayerGameEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

private const val TAG = "GmsPlayerEvents"
private const val MAX_PENDING = 300
private const val MAX_BATCH = 30

/** One queue per authenticated Games connection. No timers or workers when empty. */
internal class PlayerGameEvents(
    private val scope: CoroutineScope,
    private val packageName: String,
    private val send: suspend (JSONObject) -> JSONObject,
) {
    private val pending = ArrayDeque<JSONObject>()
    private var running = false
    private var flush = CompletableDeferred<Unit>()

    fun record(events: List<PlayerGameEvent>) {
        if (events.isEmpty()) return
        require(events.size <= MAX_PENDING) { "Too many player events" }
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val batch = events.map { encode(it, now, elapsed) }
        synchronized(pending) {
            check(scope.isActive && pending.size + batch.size <= MAX_PENDING) { "Player event queue unavailable" }
            pending.addAll(batch)
            if (pending.size >= MAX_BATCH) flush.complete(Unit)
            if (running) return
            running = true
            scope.launch(Dispatchers.IO) { drain() }
        }
    }

    fun requestUpload() = synchronized(pending) {
        if (pending.isNotEmpty()) flush.complete(Unit)
    }

    private suspend fun drain() {
        while (true) {
            val signal = synchronized(pending) {
                if (pending.isEmpty()) {
                    running = false
                    return
                }
                flush
            }
            // Coalesce consecutive recordEvent calls. Explicit flush wakes this wait immediately.
            withTimeoutOrNull(250L) { signal.await() }
            var batch = synchronized(pending) {
                val result = List(minOf(MAX_BATCH, pending.size)) { pending.removeFirst() }
                if (pending.isEmpty()) flush = CompletableDeferred()
                result
            }
            for (attempt in 0..1) {
                try {
                    val response = send(request(packageName, batch))
                    val failed = failures(response, batch.size)
                    if (failed.isEmpty()) {
                        Log.d(TAG, "Uploaded player event batch count=" + batch.size)
                        break
                    }
                    val retry = failed.filterValues { it == 4 || it == 8 || it == 14 }.keys
                    if (retry.size != failed.size || attempt == 1) Log.w(TAG, "Player events rejected count=" + failed.size)
                    if (retry.isEmpty()) break
                    batch = retry.map { batch[it] }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VolleyError) {
                    val code = e.networkResponse?.statusCode
                    if (attempt == 1 || (code != null && code != 429 && code !in 500..599)) {
                        Log.w(TAG, "Player event upload failed HTTP=" + (code ?: 0))
                        break
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Player event upload failed " + e.javaClass.simpleName)
                    break
                }
                // Only retry transient failures. Retain event IDs to avoid duplicate recording.
                if (attempt == 0) delay(1000L)
            }
        }
    }

    companion object {
        private fun timestamp(millis: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).run {
            timeZone = TimeZone.getTimeZone("UTC")
            format(Date(millis))
        }

        @JvmStatic fun encode(event: PlayerGameEvent, now: Long, elapsed: Long): JSONObject {
            val name = event.eventName
            require(!name.isNullOrEmpty() && name.length <= 100) { "Invalid player event name" }
            require(event.elapsedRealtimeMillis in 0..elapsed) { "Invalid elapsed event time" }
            val data = event.eventProperties
            val properties = JSONObject()
            if (data != null) {
                require(data.size() <= 25) { "Too many event properties" }
                for (key in data.keySet()) {
                    require(key.length in 1..100) { "Invalid event property name" }
                    @Suppress("DEPRECATION")
                    val property = when (val value = data.get(key)) {
                        is Long -> JSONObject().put("intValue", value.toString())
                        is Double -> JSONObject().put("doubleValue", value.also { require(it.isFinite()) })
                        is Boolean -> JSONObject().put("boolValue", value)
                        is String -> JSONObject().put("stringValue", value.also { require(it.length <= 1024) })
                        else -> throw IllegalArgumentException("Unsupported event property type")
                    }
                    properties.put(key, property)
                }
            }
            return JSONObject().put("eventId", UUID.randomUUID().toString())
                .put("eventName", name).put("eventProperties", properties)
                .put("eventTime", timestamp(now - (elapsed - event.elapsedRealtimeMillis)))
        }

        @JvmStatic fun request(packageName: String, events: List<JSONObject>): JSONObject {
            require(events.size in 1..MAX_BATCH)
            return JSONObject().put("packageName", packageName)
                .put("requestTime", timestamp(System.currentTimeMillis()))
                .put("events", JSONArray(events))
        }

        @JvmStatic fun failures(response: JSONObject, size: Int): Map<Int, Int> {
            if (!response.has("failedRequests")) return emptyMap()
            val errors = response.getJSONObject("failedRequests")
            return errors.keys().asSequence().associate { key ->
                val index = key.toInt()
                require(index in 0 until size)
                index to errors.getJSONObject(key).getInt("code")
            }
        }
    }
}
