package com.avilevi.findmykids.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom

data class Child(val childId: String, val name: String, val deviceType: String)

data class Fix(
    val lat: Double,
    val lon: Double,
    val accuracy: Int,
    val battery: Int?,
    val seen: String,
    val warnings: String?,
)

class ApiException(val code: Int, message: String) : IOException(message)

class UnauthorizedException : IOException("unauthorized")

/**
 * The account's API, exactly as the app speaks it: GET with `?method=<ns>.<method>`,
 * the OAuth access token as `u=`, and the legacy token exchanged for it at
 * `/auth/v1/session/exchange-legacy`. Runs on the user's own credentials only.
 */
class FmkApi(private val store: SecretStore) {

    data class Session(
        var legacy: String? = null,
        var access: String? = null,
        var refresh: String? = null,
        var expiresAt: Long = 0L,
        var email: String? = null,
        var deviceUid: String? = null,
    )

    fun session(): Session = store.loadSession()

    private fun persist(session: Session) = store.saveSession(session)

    fun deviceUid(session: Session = session()): String {
        session.deviceUid?.takeIf { it.isNotEmpty() }?.let { return it }
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz" // the app's own alphabet
        val random = SecureRandom()
        val uid = (1..10).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        session.deviceUid = uid
        persist(session)
        return uid
    }

    suspend fun sendCode(email: String) {
        http(
            "GET", "/user/sendAuthCodeByEmail",
            mapOf("email" to email, "deviceUid" to deviceUid()),
        )
    }

    suspend fun login(email: String, code: String) {
        val session = session()
        val answer = http(
            "GET", "/user/authByEmailAndCodeV2",
            mapOf("email" to email, "code" to code, "deviceUid" to deviceUid(session)),
        )
        val legacy = extractLegacy(answer.opt("result"))
            ?: throw IOException("login returned no token")
        session.legacy = legacy
        session.email = email
        session.access = null
        session.refresh = null
        session.expiresAt = 0
        persist(session)
        exchange(session)
    }

    /**
     * The login answer carries the token either as a plain string or under
     * u / token / newToken / new_token, mirroring the app's own extraction.
     */
    private fun extractLegacy(result: Any?): String? {
        if (result is String && result.isNotEmpty() && result != "false") return result
        if (result is JSONObject) {
            for (key in listOf("u", "token", "newToken", "new_token")) {
                val value = result.opt(key)
                if (value is String && value.isNotEmpty()) return value
            }
            for (key in listOf("token", "newToken", "new_token")) {
                val token = result.optJSONObject(key) ?: continue
                token.optString("access_token").takeIf { it.isNotEmpty() }?.let { return it }
            }
            result.optString("access_token").takeIf { it.isNotEmpty() }?.let { return it }
            result.optString("accessToken").takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    private suspend fun exchange(session: Session) {
        val legacy = session.legacy ?: throw IOException("not logged in")
        val body = JSONObject().apply {
            put("legacy_token", legacy)
            put("platform", "android")
            put("device_id", deviceUid(session))
            put("app_version", "2013281")
        }
        val answer = http("POST", "/auth/v1/session/exchange-legacy", emptyMap(), body.toString())
        val result = answer.optJSONObject("result")
            ?: throw IOException("token exchange failed: ${answer.opt("errorText")}")
        val access = result.optString("access_token")
        if (access.isEmpty()) throw IOException("token exchange returned no access_token")
        session.access = access
        session.refresh = result.optString("refresh_token").ifEmpty { null }
        session.expiresAt = System.currentTimeMillis() + result.optLong("expires_in", 3600L) * 1000L
        persist(session)
    }

    private suspend fun accessToken(session: Session): String {
        if (session.access.isNullOrEmpty() || System.currentTimeMillis() > session.expiresAt - 60_000L) {
            exchange(session)
        }
        return session.access!!
    }

    /**
     * The account's children: its own (`getChildren`) plus its family circles'
     * children. A second parent's account has no `getChildren` rows — the
     * children it watches are members of its family circle (`/v2/user/circles`),
     * whose child member `user_id` is the same childId the geo APIs take.
     */
    suspend fun children(): List<Child> {
        val session = session()
        val own = authedGet("/user/getChildren", emptyMap(), session).optJSONObject("result")
        val children = LinkedHashMap<String, Child>()
        // Children keyed by relation id in the answer; the geo APIs want the DTO's childId.
        own?.keys()?.asSequence()?.forEach { relationId ->
            val child = own.optJSONObject(relationId) ?: return@forEach
            val id = child.optString("childId").ifEmpty { relationId }
            children[id] = Child(
                childId = id,
                name = child.optString("name"),
                deviceType = child.optString("deviceType"),
            )
        }
        val shared = if (children.isEmpty()) {
            // The only source for a second-parent account: surface its failure.
            circleChildren(session)
        } else {
            // Enrichment for a mixed account; the own children stand if it fails.
            try {
                circleChildren(session)
            } catch (e: IOException) {
                emptyList()
            }
        }
        shared.forEach { children.putIfAbsent(it.childId, it) }
        return children.values.toList()
    }

    private suspend fun circleChildren(session: Session): List<Child> {
        val result = authedGet("/v2/user/circles", emptyMap(), session).optJSONObject("result")
            ?: return emptyList()
        val users = result.optJSONArray("users") ?: JSONArray()
        val profiles = (0 until users.length()).mapNotNull { users.optJSONObject(it) }
            .associateBy { it.optString("user_id") }
        val circles = result.optJSONArray("circles_info") ?: JSONArray()
        val children = LinkedHashMap<String, Child>()
        for (i in 0 until circles.length()) {
            val members = circles.optJSONObject(i)?.optJSONArray("members") ?: continue
            for (j in 0 until members.length()) {
                val member = members.optJSONObject(j) ?: continue
                if (member.optString("role") != "Child") continue
                val status = member.optString("status")
                if (status.isNotEmpty() && status != "Active") continue
                val id = member.optString("user_id")
                if (id.isEmpty()) continue
                val profile = profiles[id]
                children.putIfAbsent(
                    id,
                    Child(
                        childId = id,
                        name = profile?.optJSONObject("settings")?.optString("name").orEmpty(),
                        deviceType = profile?.optString("device_type").orEmpty(),
                    ),
                )
            }
        }
        return children.values.toList()
    }

    /** Last fix + battery + warnings, one call per child. */
    suspend fun lastFix(childId: String): Fix {
        val session = session()
        val result = authedGet(
            "/user/getChildCoordAndWarnings",
            mapOf("childId" to childId),
            session,
        ).optJSONObject("result") ?: throw IOException("no result for child $childId")
        val geo = result.optJSONObject("lastGeoData")
            ?: throw IOException("no fix for child $childId")
        return Fix(
            lat = geo.optString("latitude").toDoubleOrNull() ?: 0.0,
            lon = geo.optString("longitude").toDoubleOrNull() ?: 0.0,
            accuracy = geo.optString("accuracy").toIntOrNull() ?: 0,
            battery = geo.optString("batteryLevel").toIntOrNull(),
            seen = geo.optString("setCoordsTime"),
            warnings = result.optString("warnings").takeIf { it.isNotEmpty() && it != "null" },
        )
    }

    private suspend fun authedGet(
        path: String,
        params: Map<String, String>,
        session: Session,
    ): JSONObject {
        try {
            return http("GET", path, params + ("u" to accessToken(session)))
        } catch (e: UnauthorizedException) {
            session.access = null
            session.expiresAt = 0
            persist(session)
            return http("GET", path, params + ("u" to accessToken(session)))
        }
    }

    private suspend fun http(
        method: String,
        path: String,
        params: Map<String, String>,
        body: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val query = LinkedHashMap(params)
        query["method"] = path.trimStart('/').replace('/', '.')
        val encoded = query.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        val connection = (URL(BASE + path + "?" + encoded).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", USER_AGENT)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val raw = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) throw UnauthorizedException()
            val json = runCatching { JSONObject(raw) }
                .getOrElse { throw IOException("HTTP $code: ${raw.take(200)}") }
            val error = json.optInt("error", 0)
            if (error != 0) {
                throw ApiException(error, json.optString("errorText").ifEmpty { "error $error" })
            }
            json
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val BASE = "https://api.findmykids.org"
        const val USER_AGENT = "okhttp/4.12.0"
    }
}
