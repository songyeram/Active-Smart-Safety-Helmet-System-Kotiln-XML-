// app/src/main/java/com/example/myapplication/smarthelmet/WifiCommandClient.kt
package com.example.myapplication.smarthelmet

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 서버 명령 응답 */
data class CommandResult(val success: Boolean, val detailMessage: String?)

/** /api/ready_state 스냅샷 */
data class ReadyState(
    val state: String? = null,
    val event: String? = null,
    val eventId: Long = -1L,
    val ts: String? = null,
    val detail: String? = null
)

/**
 * Wi-Fi로 라즈베리파이(Flask)와 통신하는 클라이언트.
 * - 명령: POST /api/command {"command":"UNLOCKGO1"|"UNLOCKGO2"|...}
 * - 상태: GET  /api/ready_state
 * - 핑:   GET  /api/ping
 */
class WifiCommandClient(
    private val context: Context,
    client: OkHttpClient? = null
) {
    companion object {
        private const val TAG = "WifiCommandClient"
        private const val JSON_KEY_COMMAND = "command"
        private const val JSON_KEY_OK = "ok"
        private const val JSON_KEY_DETAIL = "detail"
        private const val JSON_KEY_MESSAGE = "message"

        private const val PATH_COMMAND = "/api/command"
        private const val PATH_READY = "/api/ready_state"
        private const val PATH_PING = "/api/ping"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val DEFAULT_POLL_MS = 1000L
    }

    private val http: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** http://<host>:<port>/<path> */
    private fun url(path: String): String = PiEndpoint.httpUrl(context, path)

    // ---- 핑 ----
    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        val u = url(PATH_PING)
        val t0 = SystemClock.elapsedRealtime()
        try {
            Log.i(TAG, "→ GET $u")
            val req = Request.Builder().url(u).get().header("Accept","application/json").build()
            http.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                val dt = SystemClock.elapsedRealtime() - t0
                val okVal = runCatching { JSONObject(body).optBoolean(JSON_KEY_OK, res.isSuccessful) }
                    .getOrDefault(res.isSuccessful)
                Log.i(TAG, "← GET $u code=${res.code} ok=$okVal timeMs=$dt body=$body")
                okVal && res.isSuccessful
            }
        } catch (e: IOException) {
            Log.e(TAG, "ping failed url=$u", e); false
        } catch (t: Throwable) {
            Log.e(TAG, "ping unexpected url=$u", t); false
        }
    }

    // ---- ready_state 1회 ----
    suspend fun getReadyState(): ReadyState? = withContext(Dispatchers.IO) {
        val u = url(PATH_READY)
        val t0 = SystemClock.elapsedRealtime()
        try {
            Log.d(TAG, "→ GET $u")
            val req = Request.Builder().url(u).get().header("Accept","application/json").build()
            http.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                val dt = SystemClock.elapsedRealtime() - t0
                if (!res.isSuccessful) {
                    Log.w(TAG, "← GET $u code=${res.code} timeMs=$dt body=$body")
                    return@withContext null
                }
                val j = runCatching { JSONObject(body) }.getOrNull()
                val snap = ReadyState(
                    state  = j?.optString("state", null),
                    event  = j?.optString("event", null),
                    eventId= j?.optLong("eventId", -1L) ?: -1L,
                    ts     = j?.optString("ts", null),
                    detail = j?.optString("detail", null)
                )
                Log.i(TAG, "← GET $u ok code=${res.code} timeMs=$dt state=${snap.state} event=${snap.event} id=${snap.eventId}")
                snap
            }
        } catch (e: IOException) {
            Log.e(TAG, "getReadyState failed url=$u", e); null
        } catch (t: Throwable) {
            Log.e(TAG, "getReadyState unexpected url=$u", t); null
        }
    }

    // ------------------------------
    // 상태 폴링: 기존 버전 (원본 유지)
    // ------------------------------
    fun readyStateFlow(pollMillis: Long = DEFAULT_POLL_MS): Flow<ReadyState> =
        readyStateFlowInternal(pollMillis = pollMillis, initialBurstMs = 0L)

    // ------------------------------
    // 상태 폴링: 초기 n ms 동안 200ms 버스트 폴링 (추가)
    // ------------------------------
    private fun readyStateFlowInternal(
        pollMillis: Long = DEFAULT_POLL_MS,
        initialBurstMs: Long = 0L
    ): Flow<ReadyState> = flow {
        var lastEventId: Long = Long.MIN_VALUE
        var lastState: String? = null
        val start = SystemClock.elapsedRealtime()

        while (currentCoroutineContext().isActive) {
            val s = getReadyState()
            if (s != null) {
                val changed = (s.eventId != -1L && s.eventId != lastEventId) || (s.state != lastState)
                if (changed) {
                    emit(s)
                    if (s.eventId != -1L) lastEventId = s.eventId
                    lastState = s.state
                }
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            val interval = if (elapsed < initialBurstMs) 200L else pollMillis
            delay(interval)
        }
    }.catch { e -> Log.e(TAG, "Error in readyStateFlow", e) }

    // ---- 로컬(낙관적) 이벤트 스트림: 명령 수락 직후 즉시 UI 반응용 ----
    private val localEvents = MutableSharedFlow<ReadyState>(replay = 0, extraBufferCapacity = 8)

    /**
     * 서버 폴링 + 로컬 즉시 이벤트를 합친 통합 스트림
     * - initialBurstMs: 초반 몇 ms동안 200ms로 고속 폴링 (UI 초기지연 방지)
     */
    fun unifiedReadyStateFlow(
        pollMillis: Long = DEFAULT_POLL_MS,
        initialBurstMs: Long = 3000L
    ): Flow<ReadyState> = merge(
        readyStateFlowInternal(pollMillis = pollMillis, initialBurstMs = initialBurstMs),
        localEvents
    )

    // ---- 명령 전송 (원본 유지 + 내부에 로컬 스냅샷 emit 추가: 비호환 변경 없음) ----
    suspend fun sendCommand(command: String): CommandResult = withContext(Dispatchers.IO) {
        val normalized = normalizeCommand(command)
        val u = url(PATH_COMMAND)
        val t0 = SystemClock.elapsedRealtime()
        try {
            val json = JSONObject().apply { put(JSON_KEY_COMMAND, normalized) }.toString()
            val body = json.toRequestBody(JSON_MEDIA)
            Log.i(TAG, "→ POST $u cmd=$normalized body=$json")
            val req = Request.Builder().url(u).post(body).header("Accept","application/json").build()
            http.newCall(req).execute().use { res ->
                val text = res.body?.string().orEmpty()
                val dt = SystemClock.elapsedRealtime() - t0
                val j = runCatching { JSONObject(text) }.getOrNull()
                val okFromJson = j?.optBoolean(JSON_KEY_OK, res.isSuccessful) ?: res.isSuccessful
                val detail = j?.optString(JSON_KEY_DETAIL).takeUnless { it.isNullOrBlank() }
                    ?: j?.optString(JSON_KEY_MESSAGE).takeUnless { it.isNullOrBlank() }
                    ?: text.ifBlank { null }
                Log.i(TAG, "← POST $u code=${res.code} ok=$okFromJson timeMs=$dt detail=${detail ?: "(none)"}")

                val ok = okFromJson && res.isSuccessful

                // ★ 명령 수락 직후 즉시 UI 반응을 위한 로컬 스냅샷 emit (서버 무변경 대응)
                if (ok) {
                    val eid = System.currentTimeMillis()
                    when (normalized) {
                        "UNLOCKGO1" -> localEvents.tryEmit(
                            ReadyState(
                                state  = "WAITING_UNLOCK_STAGE1",
                                event  = "UNLOCKGO1_ACCEPTED",
                                eventId= eid,
                                ts     = null,
                                detail = "client optimistic"
                            )
                        )
                        "UNLOCKGO2" -> localEvents.tryEmit(
                            ReadyState(
                                state  = "MOVING_UNLOCK_SERVO",
                                event  = "UNLOCKGO2_ACCEPTED",
                                eventId= eid,
                                ts     = null,
                                detail = "client optimistic"
                            )
                        )
                        "LOCKGO1" -> localEvents.tryEmit(
                            ReadyState(
                                state  = "WAITING_LOCK_STAGE1",
                                event  = "LOCKGO1_ACCEPTED",
                                eventId= eid,
                                ts     = null,
                                detail = "client optimistic"
                            )
                        )
                        "LOCKGO2" -> localEvents.tryEmit(
                            ReadyState(
                                state  = "MOVING_LOCK_SERVO",
                                event  = "LOCKGO2_ACCEPTED",
                                eventId= eid,
                                ts     = null,
                                detail = "client optimistic"
                            )
                        )
                    }
                }

                CommandResult(ok, detail)
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to send command '$normalized' url=$u", e)
            CommandResult(false, e.message)
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error on command '$normalized' url=$u", t)
            CommandResult(false, t.message)
        }
    }

    // ---- 연결거부 보강: 핑 가드 + 짧은 재시도 (추가 메서드 — 원본 영향 없음) ----
    private fun isConnRefused(detail: String?): Boolean {
        val d = (detail ?: "").lowercase()
        return "connection refused" in d || "failed to connect" in d
    }

    private suspend fun ensureAlive(): Boolean {
        if (ping()) return true
        delay(200)
        return ping()
    }

    suspend fun sendCommandWithRetry(command: String, retries: Int = 2): CommandResult {
        if (!ensureAlive()) {
            return CommandResult(false, "Pi not reachable (ping)")
        }
        var last = CommandResult(false, "init")
        repeat(retries) { i ->
            last = sendCommand(command)
            if (last.success) return last
            if (!isConnRefused(last.detailMessage)) return last
            delay(250L * (i + 1)) // 250ms, 500ms ...
        }
        return sendCommand(command)
    }

    // 편의 함수 (원본 유지)
    suspend fun unlockStage1(): CommandResult = sendCommand("UNLOCKGO1")
    suspend fun unlockStage2(): CommandResult = sendCommand("UNLOCKGO2")

    // 편의 함수 (추가 — 선택 사용)
    suspend fun unlockStage1WithRetry(): CommandResult = sendCommandWithRetry("UNLOCKGO1")
    suspend fun unlockStage2WithRetry(): CommandResult = sendCommandWithRetry("UNLOCKGO2")

    // 🔧 과거 명령을 서버 관례로 정규화 (필요 최소 변경)
    private fun normalizeCommand(input: String): String {
        return when (val u = input.trim().uppercase()) {
            "UNLOCK", "UNLOCK1" -> "UNLOCKGO1"
            "LOCK", "LOCK1"     -> "LOCKGO1"   // 반납 버튼의 "LOCK"을 서버가 받는 "LOCKGO1"로 매핑
            else -> u
        }
    }

    // (옵션) 자동 UNLOCKGO2 유틸 — 기존 코드 유지
    private var lastHandledUnlockBack1Id: Long = Long.MIN_VALUE

    /** ready_state에서 UNLOCKBACK1을 새로 감지하면 자동으로 UNLOCKGO2 전송 */
    fun startAutoUnlockGo2(scope: CoroutineScope): Job = scope.launch {
        // 기존 동작 보존: 원래의 readyStateFlow() 사용
        readyStateFlow().collect { st ->
            val ev  = st.event?.uppercase()
            val eid = st.eventId
            if (ev == "UNLOCKBACK1" && eid != -1L && eid != lastHandledUnlockBack1Id) {
                lastHandledUnlockBack1Id = eid
                Log.d(TAG, "UNLOCKBACK1 detected (id=$eid) → sending UNLOCKGO2")
                runCatching { sendCommand("UNLOCKGO2") }
                    .onSuccess { Log.d(TAG, "UNLOCKGO2 sent") }
                    .onFailure { Log.w(TAG, "UNLOCKGO2 send FAILED: ${it.message}") }
            }
        }
    }
}
