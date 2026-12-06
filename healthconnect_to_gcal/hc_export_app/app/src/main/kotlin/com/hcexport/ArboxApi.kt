package com.hcexport

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.LocalDate

/**
 * The Arbox member API, as HYPR training's branded app uses it.
 *
 * Plain REST with the member's email and password; the branded `whitelabel`
 * header is what the generic login refuses without. The booking routes sit
 * behind Cloudflare, which serves a 403 HTML page to a generic user-agent —
 * the app's own `okhttp/4.12.0` gets through, so every call sends it.
 *
 * Nothing here is a public API; Arbox can change it. The payload shapes this
 * app depends on are parsed in [ArboxClasses] and pinned by JVM tests.
 */
object ArboxApi {

    private const val BASE = "https://apiappv2.arboxapp.com/api/v2/"
    const val DEFAULT_WHITELABEL = "hypr-training"
    private const val USER_AGENT = "okhttp/4.12.0"

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 40_000

    class ApiException(message: String, val code: Int = 0) : Exception(message)
    class AuthException(message: String) : Exception(message)

    data class Login(
        val token: String,
        val refreshToken: String,
        val name: String?,
        val email: String?,
    )

    /** One authenticated Arbox session. Not thread-safe; make one per operation. */
    class Client(private var whitelabel: String = DEFAULT_WHITELABEL) {

        private var token: String? = null
        private var refreshToken: String? = null
        var boxId: Int = 0
            private set
        var locationBoxId: Int = 0
            private set
        var displayName: String? = null
            private set

        private var membershipId: Int? = null

        // ── Session ─────────────────────────────────────────────────────────

        fun login(email: String, password: String): Login {
            val root = call(
                "POST", "user/login",
                JSONObject().put("email", email.trim()).put("password", password),
                authenticated = false,
            )
            val data = root.optJSONObject("data")
                ?: throw ApiException("Arbox login returned no data")
            val newToken = data.optString("token")
            if (newToken.isBlank()) throw ApiException("Arbox login returned no token")
            token = newToken
            refreshToken = data.optString("refreshToken")
            displayName = data.optString("full_name").trim().ifBlank { null }
            resolveBox(data)
            return Login(
                token = newToken,
                refreshToken = refreshToken.orEmpty(),
                name = displayName,
                email = data.optString("email").trim().ifBlank { null },
            )
        }

        private fun resolveBox(login: JSONObject) {
            val boxes = login.optJSONArray("users_boxes")
            if (boxes != null && boxes.length() > 0) {
                val first = boxes.optJSONObject(0) ?: JSONObject()
                boxId = first.optJSONObject("box")?.optInt("id") ?: 0
                locationBoxId = first.optJSONObject("locations_box")?.optInt("id") ?: 0
            }
            if (boxId > 0 && locationBoxId > 0) return
            val root = call("GET", "user/profile", null)
            val profile = root.optJSONObject("data") ?: JSONObject()
            if (boxId <= 0) boxId = profile.optJSONArray("activeBoxes")?.optInt(0) ?: 0
            if (locationBoxId <= 0) {
                locationBoxId = profile.optJSONArray("activeLocationsBox")?.optInt(0) ?: 0
            }
            if (boxId <= 0 || locationBoxId <= 0) {
                throw ApiException("the Arbox account has no active gym (box)")
            }
        }

        private fun ensure() {
            if (token.isNullOrBlank()) throw AuthException("not signed in to Arbox")
        }

        fun membershipUserId(): Int {
            ensure()
            membershipId?.let { return it }
            val root = call("GET", "boxes/$boxId/memberships/$locationBoxId", null)
            val data = root.opt("data")
            val rows = when (data) {
                is JSONArray -> (0 until data.length()).mapNotNull { data.optJSONObject(it) }
                is JSONObject -> listOf(data)
                else -> emptyList()
            }
            if (rows.isEmpty()) throw ApiException("no Arbox membership found on this account")
            val active = rows.firstOrNull { it.optString("status") == "active" } ?: rows.first()
            val id = active.optInt("id")
            if (id <= 0) throw ApiException("the Arbox membership record has no id")
            membershipId = id
            return id
        }

        // ── Timetable and program ───────────────────────────────────────────

        fun schedule(from: LocalDate, to: LocalDate): List<JSONObject> {
            ensure()
            val root = call(
                "POST", "schedule/betweenDates",
                JSONObject()
                    .put("from", from.toString() + "T00:00:00.000Z")
                    .put("to", to.toString() + "T23:59:59.999Z")
                    .put("locations_box_id", locationBoxId)
                    .put("boxes_id", boxId),
            )
            val arr = root.optJSONArray("data") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }

        fun program(day: LocalDate): JSONObject {
            ensure()
            return call("POST", "logbook/workouts", JSONObject().put("date", day.toString()))
        }

        fun findClass(scheduleId: Long, day: LocalDate): JSONObject? =
            schedule(day, day).firstOrNull { it.optLong("id") == scheduleId }

        // ── Booking ─────────────────────────────────────────────────────────

        fun book(scheduleId: Long) {
            ensure()
            val membership = membershipUserId()
            call(
                "POST", "scheduleUser/insert",
                JSONObject()
                    .put("schedule_id", scheduleId)
                    .put("membership_user_id", membership)
                    .put("extras", JSONObject.NULL),
            )
        }

        fun cancel(scheduleId: Long, scheduleUserId: Long) {
            ensure()
            call(
                "POST", "scheduleUser/delete",
                JSONObject()
                    .put("schedule_user_id", scheduleUserId)
                    .put("schedule_id", scheduleId)
                    .put("membership_user_id", membershipUserId())
                    .put("late_cancel", false),
            )
        }

        // ── HTTP ────────────────────────────────────────────────────────────

        /**
         * One API call. Returns the whole JSON root (callers read `data`);
         * throws [AuthException] on a dead token and [ApiException] on anything
         * Arbox reports in its `error` object.
         */
        private fun call(
            method: String,
            path: String,
            body: JSONObject?,
            authenticated: Boolean = true,
        ): JSONObject {
            if (authenticated) ensure()
            val conn = (URI(BASE + path).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("version", "11")
                setRequestProperty("referername", "app")
                setRequestProperty("whitelabel", whitelabel)
                setRequestProperty("User-Agent", USER_AGENT)
                token?.let { setRequestProperty("accesstoken", it) }
                refreshToken?.let { setRequestProperty("refreshtoken", it) }
            }
            return try {
                if (method == "POST") {
                    conn.doOutput = true
                    val payload = (body ?: JSONObject()).toString().toByteArray(Charsets.UTF_8)
                    conn.outputStream.use { it.write(payload) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val contentType = conn.contentType.orEmpty()
                if (!contentType.contains("json", ignoreCase = true)) {
                    throw ApiException(
                        "Arbox blocked the request (HTTP $code); the okhttp user-agent " +
                            "is required on the booking routes",
                        code,
                    )
                }
                val root = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    throw ApiException("Arbox answered HTTP $code without JSON", code)
                }
                val error = root.optJSONObject("error")
                if (error != null) {
                    val message = error.optString("messageToUser")
                        .ifBlank { error.optString("message") }
                        .ifBlank { "HTTP $code" }
                    val readable = if (message == "hasBrandedApp") {
                        "wrong whitelabel for this account"
                    } else message
                    if (code == 401) throw AuthException(readable)
                    throw ApiException(readable, code)
                }
                if (code == 401) throw AuthException("HTTP 401")
                if (code !in 200..299) throw ApiException("HTTP $code", code)
                root
            } catch (e: IOException) {
                throw ApiException("could not reach Arbox: ${e.message ?: "network error"}")
            } finally {
                conn.disconnect()
            }
        }
    }
}
