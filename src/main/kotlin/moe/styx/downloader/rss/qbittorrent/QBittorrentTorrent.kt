package moe.styx.downloader.rss.qbittorrent

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import moe.styx.downloader.rss.Torrent

@Serializable
internal data class QBittorrentTorrent(
    val name: String,
    val hash: String,
    @SerialName("added_on") val added: Long,
    val tags: String = "",
    val state: String,
    val progress: Double,
    @SerialName("amount_left") val amountLeft: Long,
) {
    fun toTorrent(): Torrent {
        val complete = progress >= 1.0 && amountLeft == 0L && state in completedStates
        return Torrent(
            name,
            hash,
            added,
            tags.split(',').map {
                it.trim()
            }.filter { it.isNotEmpty() },
            if (complete) listOf("complete") else emptyList()
        )
    }

    companion object {
        private val completedStates = setOf("uploading", "stalledUP", "queuedUP", "forcedUP", "pausedUP", "stoppedUP")
    }
}
