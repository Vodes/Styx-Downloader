package moe.styx.downloader.rss

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import moe.styx.common.extension.eqI
import moe.styx.downloader.rss.transmission.TransmissionClient
import moe.styx.downloader.utils.Log

internal suspend fun awaitTorrentCompletion(client: TorrentClient, torrent: Torrent, pollIntervalMillis: Long = 4_000) {
    var completed = false
    val description = "'${torrent.name}' (${torrent.hash})"
    while (true) {
        delay(pollIntervalMillis)
        try {
            if (!completed) {
                val found = client.listTorrents().find { it.hash eqI torrent.hash }
                if (found == null) {
                    Log.i("RSSHandler") { "Torrent $description is no longer in the client; ending its completion watch." }
                    return
                }
                if (!found.isCompleted()) continue
                completed = true
                Log.i("RSSHandler") { "Torrent $description finished downloading; cleaning up its client entry." }
                if (client is TransmissionClient) delay(9_000)
            }
            val stopped = client is TransmissionClient
            val success = if (stopped) client.stopTorrent(torrent.hash) else client.deleteTorrent(torrent.hash, deleteFiles = false)
            if (success) {
                Log.i("RSSHandler") { "${if (stopped) "Stopped" else "Removed"} torrent $description; downloaded files were retained." }
                return
            }
            Log.w("RSSHandler") { "Could not clean up torrent $description; will retry." }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Log.w("RSSHandler") { "Could not check or clean up torrent $description (${ex.javaClass.simpleName}); will retry." }
        }
    }
}
