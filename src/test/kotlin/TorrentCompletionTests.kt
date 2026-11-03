import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.styx.downloader.rss.Torrent
import moe.styx.downloader.rss.TorrentClient
import moe.styx.downloader.rss.awaitTorrentCompletion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TorrentCompletionTests {
    private val torrent = Torrent("A download", "a".repeat(40), 1)
    private val completed = torrent.copy(status = listOf("complete"))

    @Test
    fun waitsForCompletionAndRetriesFailedRemovalWithoutDeletingFiles() = runBlocking {
        val client = StubClient(mutableListOf({ listOf(torrent) }, { listOf(completed) }), mutableListOf(false, true))
        withTimeout(1_000) { awaitTorrentCompletion(client, torrent, pollIntervalMillis = 0) }
        assertEquals(2, client.listCalls)
        assertEquals(listOf(torrent.hash to false, torrent.hash to false), client.removals)
    }

    @Test
    fun aFailedPollIsRetriedRatherThanTreatedAsAnAbsentTorrent() = runBlocking {
        val client = StubClient(mutableListOf({ error("Connection failed") }, { listOf(completed) }), mutableListOf(true))
        withTimeout(1_000) { awaitTorrentCompletion(client, torrent, pollIntervalMillis = 0) }
        assertEquals(2, client.listCalls)
        assertEquals(listOf(torrent.hash to false), client.removals)
    }

    @Test
    fun anExternallyRemovedTorrentEndsTheWatchWithoutAnotherRemoval() = runBlocking {
        val client = StubClient(mutableListOf({ emptyList() }), mutableListOf())
        awaitTorrentCompletion(client, torrent, pollIntervalMillis = 0)
        assertEquals(emptyList(), client.removals)
    }

    @Test
    fun cancellationStopsPolling() {
        val client = StubClient(mutableListOf({ throw CancellationException("Stopped") }), mutableListOf())
        assertFailsWith<CancellationException> {
            runBlocking { awaitTorrentCompletion(client, torrent, pollIntervalMillis = 0) }
        }
        assertEquals(emptyList(), client.removals)
    }

    private class StubClient(
        val polls: MutableList<() -> List<Torrent>>,
        val results: MutableList<Boolean>,
    ) : TorrentClient("", "") {
        var listCalls = 0
        val removals = mutableListOf<Pair<String, Boolean>>()

        override fun authenticate() = true
        override fun listTorrents(): List<Torrent> {
            listCalls++
            return polls.removeAt(0)()
        }
        override fun addTorrentByURL(torrentURL: String, destinationDir: String, start: Boolean): Torrent? = null
        override fun deleteTorrent(hash: String, deleteFiles: Boolean): Boolean {
            removals.add(hash to deleteFiles)
            return results.removeAt(0)
        }
    }
}
