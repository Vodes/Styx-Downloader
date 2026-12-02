package moe.styx.downloader.rss.qbittorrent

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import moe.styx.common.http.getNativeClient
import moe.styx.common.json
import moe.styx.downloader.rss.Torrent
import moe.styx.downloader.rss.TorrentClient
import moe.styx.downloader.utils.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class QBittorrentClient internal constructor(
    url: String,
    user: String,
    pass: String,
    private val watchedDirectories: List<String>,
    private val http: HttpClient,
    private val lookupAttempts: Int = 60,
    private val pollIntervalMillis: Long = 500,
) : TorrentClient(user, pass) {
    constructor(url: String, user: String, pass: String, watchedDirectories: List<String> = emptyList()) : this(
        url,
        user,
        pass,
        watchedDirectories,
        getNativeClient {
            install(HttpCookies)
            install(HttpTimeout) { requestTimeoutMillis = 10_000 }
            expectSuccess = false
        },
    )

    private val baseURL = url.trim().trimEnd('/').also {
        val parsed = Url(it)
        require(parsed.protocol in listOf(URLProtocol.HTTP, URLProtocol.HTTPS) && parsed.host.isNotBlank()) {
            "qBittorrent requires an HTTP(S) WebUI URL."
        }
        require(parsed.user.isNullOrBlank() && parsed.password.isNullOrBlank() && parsed.parameters.isEmpty() && parsed.fragment.isBlank()) {
            "Use the separate qBittorrent credentials and a WebUI URL without query parameters or a fragment."
        }
    }
    private val origin = URLBuilder(baseURL).apply { encodedPath = "/" }.buildString().trimEnd('/')
    private var majorVersion: Int? = null
    private val pendingAdds = ConcurrentHashMap<String, PendingAddition>()
    private val tagsToDelete = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    override fun authenticate(): Boolean = runBlocking {
        try {
            val response = post("auth/login", parametersOf("username" to listOf(user), "password" to listOf(pass)))
            val body = response.bodyAsText().trim()
            // 4.x/early 5.x return "Ok."; 5.3 returns 204 and a dynamically named session cookie.
            if (!response.status.isSuccess() || (body.isNotEmpty() && body != "Ok.")) {
                Log.e("QBittorrentClient") { "Authentication failed (HTTP ${response.status.value})." }
                return@runBlocking false
            }
            val versionResponse = get("app/version")
            check(versionResponse.status.isSuccess()) { "Authenticated version request failed." }
            val version = Regex("^v?(\\d+)\\.(\\d+)(?:\\.|$)").find(versionResponse.bodyAsText().trim())
            val major = version?.groupValues?.get(1)?.toIntOrNull()
            val minor = version?.groupValues?.get(2)?.toIntOrNull()
            check(major != null && minor != null && ((major == 4 && minor >= 6) || major == 5)) {
                "qBittorrent 4.6 or 5.x is required."
            }
            majorVersion = major
            return@runBlocking true
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.e("QBittorrentClient") { "Could not authenticate or verify the server version (${ex.javaClass.simpleName})." }
            return@runBlocking false
        }
    }

    override fun listTorrents(): List<Torrent> = runBlocking { fetchTorrents() }

    override fun addTorrentByURL(torrentURL: String, destinationDir: String, start: Boolean): Torrent? = runBlocking {
        try {
            require('\n' !in torrentURL && '\r' !in torrentURL) { "Only one torrent URL can be added at a time." }
            val torrentURLParsed = Url(torrentURL)
            require(torrentURLParsed.protocol in listOf(URLProtocol.HTTP, URLProtocol.HTTPS) && torrentURLParsed.host.isNotBlank()) {
                "Only HTTP(S) torrent URLs are supported."
            }
            val destination = File(destinationDir).toPath().normalize()
            require(destination.isAbsolute && destination.fileName != null) { "An absolute download directory is required." }
            val previous = pendingAdds[torrentURL]
            if (previous != null && (previous.destination != destination.toString() || previous.start != start)) {
                Log.e("QBittorrentClient") { "A pending addition already exists with different download settings; leaving it unchanged." }
                return@runBlocking null
            }
            val pending = previous ?: PendingAddition("styx-${UUID.randomUUID()}", destination.toString(), start)
            val tag = pending.tag
            val staging = destination.resolveSibling("${destination.fileName}.styx-incomplete").resolve(tag)
            val canonicalStaging = staging.toFile().canonicalFile.toPath()
            require(
                (watchedDirectories + destination.toString()).filter { it.isNotBlank() }.none {
                    canonicalStaging.startsWith(File(it).canonicalFile.toPath())
                }
            ) { "The qBittorrent staging directory must be outside both watched RSS directories." }
            if (majorVersion == null && !authenticate())
                return@runBlocking null
            if (previous != null) {
                fetchTorrents(tag).singleOrNull { it.hasTag(tag) }?.let {
                    return@runBlocking confirmAddition(torrentURL, pending, it)
                }
            }

            // Keep correlation across timeouts and uncertain responses so an RSS retry can recover a late addition.
            pendingAdds[torrentURL] = pending
            val response = authenticatedRequest {
                post(
                    "torrents/add",
                    parameters {
                        append("urls", torrentURL)
                        append("savepath", destination.toString())
                        append("downloadPath", staging.toString())
                        append("useDownloadPath", "true")
                        append("autoTMM", "false")
                        append(if (majorVersion == 4) "paused" else "stopped", (!start).toString())
                        append("tags", tag)
                    }
                )
            }
            val responseBody = response.bodyAsText()
            if (!response.status.isSuccess() || !additionAccepted(responseBody)) {
                if (previous == null && (response.status.value in 400..499 || responseBody.trim() == "Fails.")) {
                    pendingAdds.remove(torrentURL, pending)
                    tagsToDelete.add(tag)
                    cleanupTags()
                }
                Log.e("QBittorrentClient") { "Torrent addition was rejected (HTTP ${response.status.value})." }
                return@runBlocking null
            }
            // A URL is acknowledged before metadata is fetched, including JSON replies with no IDs in newer versions.
            val torrent = withTimeoutOrNull(30_000) {
                repeat(lookupAttempts) {
                    fetchTorrents(tag).singleOrNull { it.hasTag(tag) }?.let { return@withTimeoutOrNull it }
                    delay(pollIntervalMillis)
                }
                null
            }
            if (torrent == null)
                Log.e("QBittorrentClient") { "No newly added torrent appeared for request $tag; retaining it for the next RSS retry." }
            return@runBlocking torrent?.let { confirmAddition(torrentURL, pending, it) }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.e("QBittorrentClient") { "Could not add torrent (${ex.javaClass.simpleName})." }
            return@runBlocking null
        }
    }

    override fun deleteTorrent(hash: String, deleteFiles: Boolean): Boolean = runBlocking {
        try {
            require(hash.matches(Regex("(?i)[0-9a-f]{40}(?:[0-9a-f]{24})?"))) { "A single torrent hash is required." }
            val response = authenticatedRequest {
                post("torrents/delete", parametersOf("hashes" to listOf(hash), "deleteFiles" to listOf(deleteFiles.toString())))
            }
            return@runBlocking response.status.isSuccess().also {
                if (!it)
                    Log.e("QBittorrentClient") { "Could not remove torrent $hash (HTTP ${response.status.value})." }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.e("QBittorrentClient") { "Could not remove torrent (${ex.javaClass.simpleName})." }
            return@runBlocking false
        }
    }

    private suspend fun fetchTorrents(tag: String? = null): List<Torrent> {
        cleanupTags()
        val response = authenticatedRequest {
            http.get("$baseURL/api/v2/torrents/info") {
                sessionHeaders()
                if (tag != null) parameter("tag", tag)
            }
        }
        check(response.status.isSuccess()) { "qBittorrent torrent listing failed (HTTP ${response.status.value})." }
        return json.decodeFromString<List<QBittorrentTorrent>>(response.bodyAsText()).map { it.toTorrent() }.sortedByDescending { it.added }
    }

    private suspend fun authenticatedRequest(request: suspend () -> HttpResponse): HttpResponse {
        var response = request()
        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
            if (authenticate()) response = request()
        }
        return response
    }

    private suspend fun get(endpoint: String) = http.get("$baseURL/api/v2/$endpoint") { sessionHeaders() }

    private suspend fun post(endpoint: String, form: Parameters) = http.submitForm("$baseURL/api/v2/$endpoint", form) { sessionHeaders() }

    private fun HttpRequestBuilder.sessionHeaders() {
        header(HttpHeaders.Origin, origin)
        header(HttpHeaders.Referrer, "$baseURL/")
    }

    private fun additionAccepted(body: String): Boolean {
        if (body.trim() == "Ok." || body.isBlank()) return true
        val result = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return false
        return (result["success_count"]?.jsonPrimitive?.intOrNull ?: 0) > 0 ||
            (result["pending_count"]?.jsonPrimitive?.intOrNull ?: 0) > 0
    }

    private suspend fun confirmAddition(url: String, pending: PendingAddition, torrent: Torrent): Torrent {
        pendingAdds.remove(url, pending)
        tagsToDelete.add(pending.tag)
        cleanupTags()
        Log.i("QBittorrentClient") { "Added '${torrent.name}' (${torrent.hash}) to ${pending.destination}." }
        return if (pending.tag in tagsToDelete) torrent else torrent.copy(tags = torrent.tags.filterNot { it == pending.tag })
    }

    private suspend fun cleanupTags() {
        val tags = tagsToDelete.toList()
        if (tags.isEmpty()) return
        try {
            val response = authenticatedRequest {
                post("torrents/deleteTags", parametersOf("tags", tags.joinToString(",")))
            }
            if (response.status.isSuccess())
                tagsToDelete.removeAll(tags.toSet())
            else
                Log.w("QBittorrentClient") { "Temporary tag cleanup failed (HTTP ${response.status.value}); will retry on the next torrent listing." }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.w("QBittorrentClient") { "Temporary tag cleanup failed (${ex.javaClass.simpleName}); will retry on the next torrent listing." }
        }
    }

    private data class PendingAddition(val tag: String, val destination: String, val start: Boolean)
}
