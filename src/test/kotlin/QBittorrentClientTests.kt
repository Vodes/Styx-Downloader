package moe.styx.downloader.rss.qbittorrent

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import java.io.File
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val QBIT_URL = "http://qbit.test"
private val testRoot: Path = Path.of("").toAbsolutePath().root
private val downloadsDir: String = testPath("srv", "downloads")

private fun testPath(vararg segments: String): String =
    segments.fold(testRoot, Path::resolve).normalize().toString()

private data class Reply(
    val status: HttpStatusCode,
    val body: String,
    val cookie: String?,
)

private class MockQBit(
    private val cleanupHandler: ((HttpRequestData) -> Reply)? = null,
    private val handler: (HttpRequestData) -> Reply,
) : AutoCloseable {
    val requests = mutableListOf<HttpRequestData>()
    val client = HttpClient(MockEngine) {
        expectSuccess = false
        install(HttpCookies)
        engine {
            addHandler { request ->
                requests += request
                assertSessionHeaders(request)
                val reply = if (request.url.encodedPath == "/api/v2/torrents/deleteTags") {
                    cleanupHandler?.invoke(request) ?: response()
                } else {
                    handler(request)
                }
                respond(
                    content = reply.body,
                    status = reply.status,
                    headers = reply.cookie?.let { headersOf(HttpHeaders.SetCookie, it) } ?: headersOf(),
                )
            }
        }
    }

    override fun close() = client.close()
}

private fun response(
    status: HttpStatusCode = HttpStatusCode.OK,
    body: String = "",
    cookie: String? = null,
): Reply = Reply(status, body, cookie)

private fun assertSessionHeaders(request: HttpRequestData) {
    assertEquals(QBIT_URL, request.headers[HttpHeaders.Origin])
    assertEquals("$QBIT_URL/", request.headers[HttpHeaders.Referrer])
}

private fun assertFormRequest(request: HttpRequestData, expectedPath: String): Parameters {
    assertEquals(HttpMethod.Post, request.method)
    assertEquals(expectedPath, request.url.encodedPath)
    assertSessionHeaders(request)
    assertTrue(request.body is FormDataContent)
    assertTrue(request.body.contentType.toString().startsWith(ContentType.Application.FormUrlEncoded.toString()))
    return (request.body as FormDataContent).formData
}

private fun infoItem(
    name: String,
    hash: String,
    added: Long,
    tags: String = "",
    state: String = "downloading",
    progress: Double = 0.25,
    amountLeft: Long = 10,
) = """{"name":"$name","hash":"$hash","added_on":$added,"tags":"$tags","state":"$state","progress":$progress,"amount_left":$amountLeft}"""

private fun qbitClient(
    server: MockQBit,
    watchedDirectories: List<String> = emptyList(),
    lookupAttempts: Int = 3,
) = QBittorrentClient(
    QBIT_URL,
    "alice",
    "secret",
    watchedDirectories,
    server.client,
    lookupAttempts = lookupAttempts,
    pollIntervalMillis = 0,
)

class QBittorrentClientTests {

    @Test
    fun legacyLoginAcceptsOkAndChecksVersion() {
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/login" -> {
                    val form = assertFormRequest(request, "/api/v2/auth/login")
                    assertEquals("alice", form["username"])
                    assertEquals("secret", form["password"])
                    response(body = "Ok.", cookie = "SID=legacy; Path=/")
                }

                "/api/v2/app/version" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    assertSessionHeaders(request)
                    assertContains(request.headers[HttpHeaders.Cookie].orEmpty(), "SID=legacy")
                    response(body = "4.6.0")
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            assertTrue(qbitClient(server).authenticate())
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun latestLoginAcceptsEmpty204AndDynamicCookie() {
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/login" -> {
                    assertFormRequest(request, "/api/v2/auth/login")
                    response(HttpStatusCode.NoContent, cookie = "QBT_SID_8080=latest; Path=/")
                }

                "/api/v2/app/version" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    assertSessionHeaders(request)
                    response(body = "v5.3.0")
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            assertTrue(qbitClient(server).authenticate())
            assertTrue(server.requests[1].headers[HttpHeaders.Cookie].orEmpty().contains("QBT_SID_8080=latest"))
        }
    }

    @Test
    fun loginRejectsFailsBodyUnauthorizedAndTooOldVersion() {
        val cases = listOf(
            Triple(HttpStatusCode.OK, "Fails.", null),
            Triple(HttpStatusCode.Unauthorized, "", null),
            Triple(HttpStatusCode.OK, "Ok.", "4.5.9"),
        )

        for ((loginStatus, loginBody, version) in cases) {
            MockQBit { request ->
                when (request.url.encodedPath) {
                    "/api/v2/auth/login" -> response(loginStatus, loginBody)

                    "/api/v2/app/version" -> {
                        assertSessionHeaders(request)
                        response(body = version ?: error("version must not be queried"))
                    }

                    else -> error("unexpected ${request.method} ${request.url}")
                }
            }.use { server ->
                assertFalse(qbitClient(server).authenticate())
            }
        }
    }

    @Test
    fun listingRetriesOnceAfter401Or403AndFailedReauthenticationThrows() {
        for (expiredStatus in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)) {
            var infoCalls = 0
            var loginCalls = 0
            MockQBit { request ->
                when (request.url.encodedPath) {
                    "/api/v2/torrents/info" -> {
                        assertSessionHeaders(request)
                        if (++infoCalls == 1) response(expiredStatus)
                        else response(body = "[${infoItem("found", "a".repeat(40), 10)}]")
                    }

                    "/api/v2/auth/login" -> {
                        loginCalls++
                        response(body = "Ok.", cookie = "SID=renewed; Path=/")
                    }

                    "/api/v2/app/version" -> response(body = "4.6.0")

                    else -> error("unexpected ${request.method} ${request.url}")
                }
            }.use { server ->
                val torrents = qbitClient(server).listTorrents()
                assertEquals(1, torrents.size)
                assertEquals(2, infoCalls)
                assertEquals(1, loginCalls)
            }
        }

        var failedLoginCalls = 0
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/torrents/info" -> response(HttpStatusCode.Unauthorized)

                "/api/v2/auth/login" -> {
                    failedLoginCalls++
                    response(body = "Fails.")
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            assertFails { qbitClient(server).listTorrents() }
            assertEquals(1, failedLoginCalls)
        }

        var infoCalls = 0
        var unauthorizedLoginCalls = 0
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/torrents/info" -> {
                    infoCalls++
                    response(HttpStatusCode.Unauthorized)
                }

                "/api/v2/auth/login" -> {
                    unauthorizedLoginCalls++
                    response(HttpStatusCode.Unauthorized)
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            assertFails { qbitClient(server).listTorrents() }
            assertEquals(1, infoCalls)
            assertEquals(1, unauthorizedLoginCalls)
        }
    }

    @Test
    fun listingMapsCompletionStatesAndSortsByNewestAddedTime() {
        val completedStates = listOf("uploading", "stalledUP", "pausedUP", "stoppedUP", "queuedUP", "forcedUP")
        val entries = completedStates.mapIndexed { index, state ->
            infoItem("$state", ("a" + index.toString()).padEnd(40, 'a'), 100L - index, " styx, alpha , ", state, 1.0, 0)
        }
        MockQBit { request ->
            assertEquals("/api/v2/torrents/info", request.url.encodedPath)
            assertSessionHeaders(request)
            response(body = "[${entries.joinToString(",")}]")
        }.use { server ->
            val torrents = qbitClient(server).listTorrents()
            assertEquals(completedStates, torrents.map { it.name })
            assertTrue(torrents.all { it.isCompleted() })
            assertEquals(listOf("styx", "alpha"), torrents.first().tags)
            assertTrue(torrents.first().added > torrents.last().added)
        }
    }

    @Test
    fun listingNeverMarksNonUploadStatesOrIncompleteItemsComplete() {
        val incompleteStates = listOf(
            "moving", "checkingUP", "checkingDL", "checkingResumeData", "error", "missingFiles",
            "unknown", "metaDL", "pausedDL", "stoppedDL",
        )
        val entries = incompleteStates.mapIndexed { index, state ->
            infoItem(state, ("b" + index.toString()).padEnd(40, 'b'), index.toLong(), state = state, progress = 1.0, amountLeft = 0)
        } + listOf(
            infoItem("partial-progress", "c".repeat(40), 100, state = "uploading", progress = 0.99, amountLeft = 0),
            infoItem("remaining", "d".repeat(40), 101, state = "uploading", progress = 1.0, amountLeft = 1),
        )
        MockQBit { response(body = "[${entries.joinToString(",")}]") }.use { server ->
            assertTrue(qbitClient(server).listTorrents().none { it.isCompleted() })
        }
    }

    @Test
    fun failedHttpListingThrowsInsteadOfReturningEmpty() {
        MockQBit { response(HttpStatusCode.InternalServerError, "failure") }.use { server ->
            assertFails { qbitClient(server).listTorrents() }
        }
    }

    @Test
    fun addUsesVersionSpecificPauseFieldAndCorrelatesByUniqueTag() {
        for ((version, expectedField) in listOf("4.6.0" to "paused", "5.3.0" to "stopped")) {
            for (start in listOf(true, false)) {
                var tag: String? = null
                var infoCalls = 0
                MockQBit { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/auth/login" -> response(body = "Ok.", cookie = "SID=add; Path=/")

                        "/api/v2/app/version" -> response(body = version)

                        "/api/v2/torrents/add" -> {
                            val form = assertFormRequest(request, "/api/v2/torrents/add")
                            val requestTag = form["tags"] ?: error("missing staging tag")
                            tag = requestTag
                            assertFalse(requestTag.contains(','))
                            val parsedTag = requestTag.removePrefix("styx-")
                            UUID.fromString(parsedTag)
                            assertEquals("https://tracker.test/file.torrent", form["urls"])
                            assertEquals(downloadsDir, form["savepath"])
                            assertEquals(testPath("srv", "downloads.styx-incomplete", requestTag), form["downloadPath"])
                            assertEquals("true", form["useDownloadPath"])
                            assertEquals("false", form["autoTMM"])
                            assertEquals((!start).toString(), form[expectedField])
                            assertNull(form[if (expectedField == "paused") "stopped" else "paused"])
                            assertNull(form["ratioLimit"])
                            assertNull(form["seedingTimeLimit"])
                            response(body = "Ok.")
                        }

                        "/api/v2/torrents/info" -> {
                            val requestTag = tag ?: error("add request was not observed")
                            assertEquals(requestTag, request.url.parameters["tag"])
                            if (++infoCalls == 1) {
                                response(body = "[]")
                            } else {
                                response(
                                    body = "[${
                                        infoItem("unrelated", "e".repeat(40), 20, "other", state = "uploading", progress = 1.0, amountLeft = 0)
                                    },${
                                        infoItem(
                                            "matched",
                                            "f".repeat(40),
                                            10,
                                            " $requestTag, other ",
                                            state = "uploading",
                                            progress = 1.0,
                                            amountLeft = 0
                                        )
                                    }]",
                                )
                            }
                        }

                        else -> error("unexpected ${request.method} ${request.url}")
                    }
                }.use { server ->
                    val torrent = qbitClient(server).addTorrentByURL(
                        "https://tracker.test/file.torrent",
                        "$downloadsDir${File.separator}.${File.separator}",
                        start,
                    )
                    assertNotNull(torrent)
                    assertEquals(2, infoCalls)
                    assertEquals("matched", torrent.name)
                    assertEquals("f".repeat(40), torrent.hash)
                    assertEquals(listOf("other"), torrent.tags)
                }
            }
        }
    }

    @Test
    fun successfulCorrelationDeletesOnlyTheGeneratedTagAfterPolling() {
        for (cleanupStatus in listOf(HttpStatusCode.OK, HttpStatusCode.NoContent)) {
            var generatedTag: String? = null
            var correlationSeen = false
            var cleanupCalls = 0
            MockQBit(
                handler = { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/auth/login" -> response(body = "Ok.")

                        "/api/v2/app/version" -> response(body = "5.3.0")

                        "/api/v2/torrents/add" -> {
                            generatedTag = assertFormRequest(request, "/api/v2/torrents/add")["tags"]
                            response(body = "Ok.")
                        }

                        "/api/v2/torrents/info" -> {
                            val requestTag = request.url.parameters["tag"] ?: error("missing query tag")
                            assertEquals(generatedTag, requestTag)
                            correlationSeen = true
                            response(
                                body = "[${infoItem("matched", "8".repeat(40), 1, tags = " $requestTag, keep-label ")}]",
                            )
                        }

                        else -> error("unexpected ${request.method} ${request.url}")
                    }
                },
                cleanupHandler = { request ->
                    cleanupCalls++
                    assertTrue(correlationSeen)
                    val form = assertFormRequest(request, "/api/v2/torrents/deleteTags")
                    assertEquals(setOf("tags"), form.names())
                    assertEquals(generatedTag, form["tags"])
                    response(cleanupStatus)
                },
            ).use { server ->
                val torrent = qbitClient(server).addTorrentByURL(
                    "https://tracker.test/file.torrent",
                    downloadsDir,
                )
                assertNotNull(torrent)
                assertEquals(listOf("keep-label"), torrent.tags)
                assertEquals(1, cleanupCalls)
            }
        }
    }

    @Test
    fun addAcceptsLegacyAndPendingResponsesButRejectsFailuresAndConflictWithoutReauth() {
        for (addResponse in listOf(response(body = "Ok."), response(HttpStatusCode.Accepted, "{\"pending_count\":1}"))) {
            var tag: String? = null
            MockQBit { request ->
                when (request.url.encodedPath) {
                    "/api/v2/auth/login" -> response(body = "Ok.")

                    "/api/v2/app/version" -> response(body = "5.3.0")

                    "/api/v2/torrents/add" -> {
                        tag = assertFormRequest(request, "/api/v2/torrents/add")["tags"]
                        addResponse
                    }

                    "/api/v2/torrents/info" -> {
                        val requestTag = tag ?: error("missing add tag")
                        response(body = "[${infoItem("added", "1".repeat(40), 1, tags = requestTag)}]")
                    }

                    else -> error("unexpected ${request.method} ${request.url}")
                }
            }.use { server ->
                assertNotNull(qbitClient(server).addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
            }
        }

        for (failure in listOf(response(body = "Fails."), response(HttpStatusCode.Conflict, "error"))) {
            var loginCalls = 0
            MockQBit { request ->
                when (request.url.encodedPath) {
                    "/api/v2/auth/login" -> {
                        loginCalls++
                        response(body = "Ok.")
                    }

                    "/api/v2/app/version" -> response(body = "5.3.0")

                    "/api/v2/torrents/add" -> failure

                    else -> error("unexpected ${request.method} ${request.url}")
                }
            }.use { server ->
                assertNull(qbitClient(server).addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
                assertEquals(1, loginCalls)
            }
        }
    }

    @Test
    fun definitiveAddRejectionDoesNotPoisonTheNextDifferentRequest() {
        for (rejection in listOf(response(body = "Fails."), response(HttpStatusCode.Conflict, "error"))) {
            var addCalls = 0
            val tags = mutableListOf<String>()
            val cleanupTags = mutableListOf<String>()
            MockQBit(
                handler = { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/auth/login" -> response(body = "Ok.")

                        "/api/v2/app/version" -> response(body = "5.3.0")

                        "/api/v2/torrents/add" -> {
                            addCalls++
                            val form = assertFormRequest(request, "/api/v2/torrents/add")
                            tags += form["tags"] ?: error("missing tag")
                            if (addCalls == 1) rejection else response(body = "Ok.")
                        }

                        "/api/v2/torrents/info" -> {
                            val requestTag = request.url.parameters["tag"] ?: error("missing query tag")
                            response(body = "[${infoItem("fresh", "7".repeat(40), 1, tags = requestTag)}]")
                        }

                        else -> error("unexpected ${request.method} ${request.url}")
                    }
                },
                cleanupHandler = { request ->
                    val form = assertFormRequest(request, "/api/v2/torrents/deleteTags")
                    cleanupTags += form["tags"] ?: error("missing cleanup tag")
                    response()
                },
            ).use { server ->
                val client = qbitClient(server, lookupAttempts = 1)
                assertNull(client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
                val fresh = client.addTorrentByURL("https://tracker.test/file.torrent", testPath("srv", "other"), start = false)
                assertNotNull(fresh)
                assertEquals("fresh", fresh.name)
                assertEquals(2, addCalls)
                assertEquals(2, tags.size)
                assertFalse(tags[0] == tags[1])
                assertEquals(tags, cleanupTags)
            }
        }
    }

    @Test
    fun failedTagCleanupIsNonFatalAndRetriesOnTheNextListing() {
        for (throwOnFirstCleanup in listOf(false, true)) {
            var generatedTag: String? = null
            var infoCalls = 0
            var cleanupCalls = 0
            MockQBit(
                handler = { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/auth/login" -> response(body = "Ok.")

                        "/api/v2/app/version" -> response(body = "5.3.0")

                        "/api/v2/torrents/add" -> {
                            generatedTag = assertFormRequest(request, "/api/v2/torrents/add")["tags"]
                            response(body = "Ok.")
                        }

                        "/api/v2/torrents/info" -> {
                            infoCalls++
                            if (infoCalls == 1) {
                                val requestTag = request.url.parameters["tag"] ?: error("missing query tag")
                                response(body = "[${infoItem("matched", "9".repeat(40), 1, tags = requestTag)}]")
                            } else {
                                response(body = "[]")
                            }
                        }

                        else -> error("unexpected ${request.method} ${request.url}")
                    }
                },
                cleanupHandler = { request ->
                    cleanupCalls++
                    val form = assertFormRequest(request, "/api/v2/torrents/deleteTags")
                    assertEquals(generatedTag, form["tags"])
                    if (cleanupCalls == 1) {
                        if (throwOnFirstCleanup) error("temporary cleanup transport failure")
                        response(HttpStatusCode.InternalServerError)
                    } else {
                        response()
                    }
                },
            ).use { server ->
                val client = qbitClient(server, lookupAttempts = 1)
                val added = client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir)
                assertNotNull(added)
                assertEquals(listOf(generatedTag ?: error("missing generated tag")), added.tags)
                assertEquals(1, cleanupCalls)

                client.listTorrents()
                assertEquals(2, cleanupCalls)
            }
        }
    }

    @Test
    fun addTimeoutDoesNotAdoptOrDeleteUncorrelatedTorrents() {
        val addPath = "/api/v2/torrents/add"
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/login" -> response(body = "Ok.")
                "/api/v2/app/version" -> response(body = "5.3.0")
                addPath -> response(body = "Ok.")
                "/api/v2/torrents/info" -> response(body = "[${infoItem("duplicate", "2".repeat(40), 1, "not-styx")}]")
                "/api/v2/torrents/delete", "/api/v2/torrents/setTags" -> error("must not mutate an uncorrelated torrent")
                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            assertNull(qbitClient(server, lookupAttempts = 3).addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
            assertTrue(server.requests.none { it.url.encodedPath.endsWith("/delete") || it.url.encodedPath.contains("tag") })
        }
    }

    @Test
    fun timedOutAddKeepsItsTagForTheNextRetryWithoutPostingAgain() {
        var addCalls = 0
        var infoCalls = 0
        var originalTag: String? = null
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/login" -> response(body = "Ok.")

                "/api/v2/app/version" -> response(body = "5.3.0")

                "/api/v2/torrents/add" -> {
                    addCalls++
                    val form = assertFormRequest(request, "/api/v2/torrents/add")
                    originalTag = form["tags"]
                    response(body = "Ok.")
                }

                "/api/v2/torrents/info" -> {
                    infoCalls++
                    val requestTag = request.url.parameters["tag"]
                    assertEquals(originalTag, requestTag)
                    if (infoCalls == 1) response(body = "[]")
                    else response(body = "[${infoItem("recovered", "3".repeat(40), 1, tags = requestTag ?: error("missing query tag"))}]")
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            val client = qbitClient(server, lookupAttempts = 1)
            assertNull(client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
            assertTrue(server.requests.none { it.url.encodedPath == "/api/v2/torrents/deleteTags" })
            val recovered = client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir)
            assertNotNull(recovered)
            assertEquals("recovered", recovered.name)
            assertEquals(1, addCalls)
            assertEquals(2, infoCalls)
            assertEquals(1, server.requests.count { it.url.encodedPath == "/api/v2/torrents/deleteTags" })
        }
    }

    @Test
    fun failedLookupRetainsPendingTagForTheNextRetryWithoutPostingAgain() {
        var addCalls = 0
        var infoCalls = 0
        var originalTag: String? = null
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/login" -> response(body = "Ok.")

                "/api/v2/app/version" -> response(body = "5.3.0")

                "/api/v2/torrents/add" -> {
                    addCalls++
                    originalTag = assertFormRequest(request, "/api/v2/torrents/add")["tags"]
                    response(body = "Ok.")
                }

                "/api/v2/torrents/info" -> {
                    infoCalls++
                    val requestTag = request.url.parameters["tag"]
                    assertEquals(originalTag, requestTag)
                    if (infoCalls == 1) response(HttpStatusCode.InternalServerError, "temporary failure")
                    else response(body = "[${infoItem("listed", "4".repeat(40), 1, tags = requestTag ?: error("missing query tag"))}]")
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            val client = qbitClient(server, lookupAttempts = 1)
            assertNull(client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
            assertTrue(server.requests.none { it.url.encodedPath == "/api/v2/torrents/deleteTags" })
            assertNotNull(client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir))
            assertEquals(1, addCalls)
            assertEquals(2, infoCalls)
            assertEquals(1, server.requests.count { it.url.encodedPath == "/api/v2/torrents/deleteTags" })
        }
    }

    @Test
    fun successfulRetryUsesANewTagAndDoesNotAdoptAnOldDuplicate() {
        var addCalls = 0
        val tags = mutableListOf<String>()
        MockQBit { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/login" -> response(body = "Ok.")

                "/api/v2/app/version" -> response(body = "5.3.0")

                "/api/v2/torrents/add" -> {
                    addCalls++
                    val tag = assertFormRequest(request, "/api/v2/torrents/add")["tags"] ?: error("missing tag")
                    tags += tag
                    response(body = "Ok.")
                }

                "/api/v2/torrents/info" -> {
                    val requestTag = request.url.parameters["tag"] ?: error("missing query tag")
                    val item = infoItem("new-$addCalls", ("5" + addCalls).repeat(20), addCalls.toLong(), tags = requestTag)
                    if (addCalls == 1) {
                        response(body = "[$item]")
                    } else {
                        val old = infoItem("old-duplicate", "6".repeat(40), 99, tags = tags.first())
                        response(body = "[$old,$item]")
                    }
                }

                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.use { server ->
            val client = qbitClient(server, lookupAttempts = 1)
            val first = client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir)
            val second = client.addTorrentByURL("https://tracker.test/file.torrent", downloadsDir)
            assertNotNull(first)
            assertNotNull(second)
            assertEquals(2, addCalls)
            assertEquals(2, tags.size)
            assertFalse(tags[0] == tags[1])
            assertEquals("new-2", second.name)
        }
    }

    @Test
    fun addRejectsMagnetsRelativeDestinationsAndWatchedDirectoryStaging() {
        MockQBit { error("invalid add input must not make an HTTP request") }.use { server ->
            val client = qbitClient(server, watchedDirectories = listOf(testPath("downloads")))
            assertNull(client.addTorrentByURL("magnet:?xt=urn:btih:${"a".repeat(40)}", downloadsDir))
            assertNull(client.addTorrentByURL("https://tracker.test/a.torrent\nhttps://tracker.test/b.torrent", downloadsDir))
            assertNull(client.addTorrentByURL("https://tracker.test/file.torrent", "relative/downloads"))
            assertNull(client.addTorrentByURL("https://tracker.test/file.torrent", testPath("downloads", "temp")))
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun deleteSendsExactHashAndDeleteFilesFormForBothModesAndAccepts200Or204() {
        val hash = "a".repeat(40)
        for ((deleteFiles, status) in listOf(false to HttpStatusCode.OK, true to HttpStatusCode.NoContent)) {
            var deleteForm: Parameters? = null
            MockQBit { request ->
                when (request.url.encodedPath) {
                    "/api/v2/auth/login" -> response(body = "Ok.")

                    "/api/v2/app/version" -> response(body = "5.3.0")

                    "/api/v2/torrents/delete" -> {
                        deleteForm = assertFormRequest(request, "/api/v2/torrents/delete")
                        response(status)
                    }

                    else -> error("unexpected ${request.method} ${request.url}")
                }
            }.use { server ->
                assertTrue(qbitClient(server).deleteTorrent(hash, deleteFiles))
                val form = deleteForm ?: error("delete form was not captured")
                assertEquals(hash, form["hashes"])
                assertEquals(deleteFiles.toString(), form["deleteFiles"])
            }
        }

        MockQBit { request ->
            if (request.url.encodedPath == "/api/v2/auth/login") response(body = "Ok.")
            else if (request.url.encodedPath == "/api/v2/app/version") response(body = "5.3.0")
            else if (request.url.encodedPath == "/api/v2/torrents/delete") response(HttpStatusCode.InternalServerError)
            else error("unexpected ${request.method} ${request.url}")
        }.use { server ->
            assertFalse(qbitClient(server).deleteTorrent(hash))
        }
    }

    @Test
    fun deleteRejectsInvalidHashWithoutMakingARequest() {
        MockQBit { error("invalid hash must not make an HTTP request") }.use { server ->
            assertFalse(qbitClient(server).deleteTorrent("all"))
            assertTrue(server.requests.isEmpty())
        }
    }
}
