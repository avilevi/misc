package com.hcexport

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDate

/**
 * Boostapp (Boost) — the Power-Club member web API.
 *
 * Boost is a PHP web app wrapped in a WebView, not an Arbox-style REST API.
 * The member API lives at `app.boostapp.co.il/controllerAction/` and identifies
 * the studio with a `GetUrl` token carried on every page URL; the session is
 * the `BoostApp_session` cookie, established by the member portal's
 * username/password login (`ajax.php`, CSRF-protected) or by a six-digit code.
 *
 * This client implements the username/password route, which is what the
 * Power-Club account uses. The payload shapes are pinned by JVM tests in
 * [BoostClasses].
 */
object BoostApi {

    private const val BASE = "https://app.boostapp.co.il"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 40_000

    class BoostException(message: String) : Exception(message)

    private data class Response(val code: Int, val text: String, val contentType: String)

    /** One signed-in Boost session; make one per operation. */
    class Client(
        private val getUrl: String,
        private val timeoutMs: Int = READ_TIMEOUT_MS,
    ) {

        private val cookies = linkedMapOf<String, String>()
        var companyNum: Int = 0
            private set
        var studioName: String? = null
            private set
        var userName: String? = null
            private set

        // ── Login ───────────────────────────────────────────────────────────

        fun loginPassword(username: String, password: String) {
            if (getUrl.isBlank()) throw BoostException("the Boost studio link (GetUrl) is missing")
            val page = request(
                "GET",
                "$BASE/boostappindex.php?StudioUrl=${encode(getUrl)}",
                null,
                null,
                mapOf("Accept" to "text/html,application/xhtml+xml"),
            )
            val token = Regex("""name="csrf-token"\s+content="([^"]+)"""")
                .find(page.text)?.groupValues?.get(1)
                ?: throw BoostException("the Boost login page returned no CSRF token")

            val form = listOf(
                "StudioUrl" to getUrl,
                "email" to username.trim(),
                "password" to password,
                "remember" to "1",
                "tokenFirebase" to "",
                "tokenOS" to "",
                "action" to "login",
            ).joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

            val response = request(
                "POST",
                "$BASE/ajax.php",
                form.toByteArray(Charsets.UTF_8),
                "application/x-www-form-urlencoded; charset=UTF-8",
                mapOf(
                    "X-CSRF-TOKEN" to token,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "Referer" to "$BASE/boostappindex.php?StudioUrl=${encode(getUrl)}",
                    "Origin" to BASE,
                ),
            )
            val payload = try {
                JSONObject(response.text)
            } catch (_: Exception) {
                throw BoostException("Boost answered the login without JSON")
            }
            if (!payload.optBoolean("success")) {
                val message = payload.opt("message")
                throw BoostException(
                    when (message) {
                        is String -> message.ifBlank { "the Boost username or password is not correct" }
                        else -> "the Boost username or password is not correct"
                    }
                )
            }
            // A successful login answers with a redirect; follow it so the
            // member session cookie is set exactly as the portal does.
            val message = payload.opt("message")
            val redirect = when (message) {
                is JSONObject -> message.optString("redirect")
                is String -> message
                else -> ""
            }.trim()
            if (redirect.isNotEmpty()) {
                val url = if (redirect.startsWith("http")) redirect else "$BASE/${redirect.trimStart('/')}"
                request("GET", url, null, null, mapOf("Accept" to "text/html,application/xhtml+xml"))
            }
        }

        // ── Studio and the timetable ────────────────────────────────────────

        fun studioData(): JSONObject {
            val payload = action("/controllerAction/OrderMeeting.php", "getStudioData")
            val studio = payload.optJSONObject("studio")
            val user = payload.optJSONObject("user")
            if (studio == null || user == null) {
                throw BoostException("Boost returned no studio or user")
            }
            studioName = studio.optString("name").trim().ifBlank { null }
            userName = user.optString("name").trim().ifBlank { null }
            studio.optInt("companyNum", 0).takeIf { it > 0 }?.let { companyNum = it }
            return payload
        }

        private fun company(): Int {
            if (companyNum > 0) return companyNum
            studioData()
            if (companyNum <= 0) throw BoostException("Boost returned no company number")
            return companyNum
        }

        /**
         * The first date the studio's booking window served in the last
         * [classes] answer, or null when the answer named none. A day before
         * it is outside the window: an empty answer for such a day says
         * nothing about it.
         */
        var earliestClassDate: LocalDate? = null
            private set

        fun classes(start: LocalDate, end: LocalDate): List<JSONObject> {
            val payload = action(
                "/controllerAction/OrderClasses.php", "getClassesData",
                JSONObject()
                    .put("start_date", start.toString())
                    .put("end_date", end.toString()),
            )
            val data = payload.optJSONObject("data") ?: return emptyList()
            earliestClassDate = data.optString("earliestClassDate").take(10)
                .takeIf { it.length == 10 }
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val classes = data.optJSONArray("classes") ?: return emptyList()
            // The endpoint reports the whole enabled window (enableDays), not
            // just the requested dates, so trim it here.
            return (0 until classes.length()).mapNotNull { classes.optJSONObject(it) }
                .filter { item ->
                    val day = item.optString("startDate").take(10)
                    day >= start.toString() && day <= end.toString()
                }
        }

        fun classInfo(classId: Long): JSONObject {
            val payload = action(
                "/controllerAction/OrderClasses.php", "getClassInfo",
                JSONObject().put("classId", classId).put("companyNum", company()),
            )
            return payload.optJSONObject("data") ?: JSONObject()
        }

        /**
         * The booking options for a class. **This creates a short reservation
         * hold on Boost's side** — it is a write, so only the explicit Book
         * action may call it.
         */
        fun purchaseOptions(classId: Long): JSONObject {
            val payload = action(
                "/controllerAction/OrderClasses.php", "getPurchaseOptions",
                JSONObject()
                    .put("classStudioDateId", classId)
                    .put("companyNum", company())
                    .put("withOutUserMemberShip", false)
                    .put("orderType", 1),
            )
            return payload.optJSONObject("data") ?: JSONObject()
        }

        fun clientData(): JSONObject {
            val payload = member(
                "/controllerAction/ClientAction.php",
                JSONObject()
                    .put("action", "getClientData")
                    .put("studioUrl", getUrl),
            )
            if (!payload.optBoolean("status")) {
                throw BoostException(payload.optString("message").ifBlank { "Boost returned no client data" })
            }
            return payload.optJSONObject("data") ?: JSONObject()
        }

        // ── Booking ─────────────────────────────────────────────────────────

        fun bookWithActivity(classActId: Long, clientActivityId: Long): JSONObject {
            val payload = action(
                "/controllerAction/OrderClasses.php", "registerToClassWithClientActivity",
                JSONObject()
                    .put("companyNum", company())
                    .put("classStudioActId", classActId)
                    .put("clientActivityId", clientActivityId),
            )
            return payload.optJSONObject("data") ?: JSONObject()
        }

        fun bookFree(classDateId: Long, clientId: Long): JSONObject {
            val payload = action(
                "/controllerAction/OrderClasses.php", "registerToFreeClass",
                JSONObject()
                    .put("companyNum", company())
                    .put("classStudioDateId", classDateId)
                    .put("clientId", clientId),
            )
            return payload.optJSONObject("data") ?: JSONObject()
        }

        fun cancel(classActId: Long, actStatus: Int): JSONObject {
            val payload = action(
                "/controllerAction/OrderClasses.php", "cancelBookingToClass",
                JSONObject()
                    .put("companyNum", company())
                    .put("classStudioActId", classActId)
                    .put("actStatus", actStatus),
            )
            return payload.optJSONObject("data") ?: JSONObject()
        }

        // ── Transport ───────────────────────────────────────────────────────

        private fun action(path: String, action: String, params: JSONObject = JSONObject()): JSONObject {
            if (getUrl.isBlank()) throw BoostException("the Boost studio link (GetUrl) is missing")
            val body = JSONObject()
                .put("getUrl", getUrl)
                .put("action", action)
                .put("sessionRequire", true)
            params.keys().forEach { key -> body.put(key, params.get(key)) }
            val payload = member(path, body)
            val error = payload.optJSONObject("error")
            if (error != null) {
                throw BoostException(error.optString("message").ifBlank { "Boost rejected the request" })
            }
            if (payload.has("success") && !payload.isNull("success") && !payload.optBoolean("success", true)) {
                throw BoostException(payload.optString("message").ifBlank { "Boost refused $action" })
            }
            val status: Int? = when {
                payload.has("status") && !payload.isNull("status") -> payload.optInt("status")
                payload.has("code") && !payload.isNull("code") -> payload.optInt("code")
                else -> null
            }
            if (status != null && status != 0 && status != 200 && status != 300) {
                throw BoostException(payload.optString("message").ifBlank { "Boost answered $status to $action" })
            }
            return payload
        }

        private fun member(path: String, body: JSONObject): JSONObject {
            if (getUrl.isBlank()) throw BoostException("the Boost studio link (GetUrl) is missing")
            val response = request(
                "POST",
                BASE + path,
                body.toString().toByteArray(Charsets.UTF_8),
                "application/json",
                mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "Referer" to "$BASE/ClassWeek.php?GetUrl=${encode(getUrl)}",
                ),
            )
            val payload = try {
                JSONObject(response.text)
            } catch (_: Exception) {
                throw BoostException("Boost answered HTTP ${response.code} without JSON")
            }
            return payload
        }

        private fun request(
            method: String,
            url: String,
            body: ByteArray?,
            contentType: String?,
            headers: Map<String, String>,
        ): Response {
            var currentUrl = url
            var currentMethod = method
            var currentBody = body
            var hops = 0
            while (true) {
                val conn = (URI(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = currentMethod
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = timeoutMs
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept-Language", "he-IL,he;q=0.9,en;q=0.8")
                    headers.forEach { (key, value) -> setRequestProperty(key, value) }
                    contentType?.let { setRequestProperty("Content-Type", it) }
                    val cookie = cookieHeader()
                    if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
                }
                try {
                    if (currentBody != null && currentMethod != "GET") {
                        conn.doOutput = true
                        conn.outputStream.use { it.write(currentBody) }
                    }
                    val code = conn.responseCode
                    storeCookies(conn)
                    if (code in 300..399 && hops < 6) {
                        val location = conn.getHeaderField("Location") ?: return read(conn)
                        currentUrl = URI(currentUrl).resolve(location).toString()
                        if (code != 307 && code != 308) {
                            currentMethod = "GET"
                            currentBody = null
                        }
                        hops++
                        continue
                    }
                    return read(conn)
                } catch (e: IOException) {
                    throw BoostException("could not reach Boost: ${e.message ?: "network error"}")
                } finally {
                    conn.disconnect()
                }
            }
        }

        private fun read(conn: HttpURLConnection): Response {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return Response(code, text, conn.contentType.orEmpty())
        }

        private fun storeCookies(conn: HttpURLConnection) {
            val headers = conn.headerFields
            for ((name, values) in headers) {
                if (name.isNullOrBlank() || !name.equals("Set-Cookie", ignoreCase = true)) continue
                for (value in values.orEmpty()) {
                    val pair = value.substringBefore(';')
                    val key = pair.substringBefore('=', "").trim()
                    val cookieValue = pair.substringAfter('=', "").trim()
                    if (key.isNotEmpty()) cookies[key] = cookieValue
                }
            }
        }

        private fun cookieHeader(): String =
            cookies.entries.joinToString("; ") { (key, value) -> "$key=$value" }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * The studio token, from either the bare token or a full member URL such as
     * `https://app.boostapp.co.il/boostappindex.php?StudioUrl=67c6eef57a6fe`.
     * People copy whichever one they have; both must work.
     */
    fun studioToken(raw: String): String {
        val text = raw.trim()
        Regex("[?&](?:StudioUrl|GetUrl)=([^&\\s#]+)", RegexOption.IGNORE_CASE)
            .find(text)?.let { return it.groupValues[1] }
        return text
    }
}
