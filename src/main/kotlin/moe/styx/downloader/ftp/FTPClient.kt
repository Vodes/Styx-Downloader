package moe.styx.downloader.ftp

import com.google.common.util.concurrent.RateLimiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import moe.styx.downloader.utils.Log
import moe.styx.downloader.utils.RegexCollection
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPFile
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import org.apache.commons.net.ftp.FTPClient as FTPC
import org.apache.commons.net.ftp.FTPSClient as FTPSC

const val DEFAULT_FTP_RATE_LIMIT_BYTES_PER_SEC = 52_000_000.0

data class FtpRemoteEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModifiedMillis: Long?,
)

fun normalizeFtpPath(path: String): String {
    val cleaned = path.trim().replace('\\', '/')
    if (cleaned.isBlank() || cleaned == "/") return "/"
    val segments = cleaned.split('/').filter { it.isNotBlank() && it != "." }
    val resolved = ArrayDeque<String>()
    for (segment in segments) {
        if (segment == "..") {
            if (resolved.isNotEmpty()) resolved.removeLast()
        } else {
            resolved.addLast(segment)
        }
    }
    return if (resolved.isEmpty()) "/" else "/" + resolved.joinToString("/")
}

fun joinFtpPath(parent: String, child: String): String {
    val normalizedParent = normalizeFtpPath(parent)
    val cleanChild = child.trim().replace('\\', '/').trim('/')
    if (cleanChild.isBlank()) return normalizedParent
    return if (normalizedParent == "/") "/$cleanChild" else "$normalizedParent/$cleanChild"
}

fun sanitizeRemoteEntryName(name: String?): String? {
    val trimmed = name?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
    if ('/' in trimmed || '\\' in trimmed || '\u0000' in trimmed) return null
    return trimmed
}

fun filterFtpEntries(parentDir: String, files: Array<out FTPFile>?): List<FtpRemoteEntry> {
    if (files == null) return emptyList()
    val normalizedParent = normalizeFtpPath(parentDir)
    return files.mapNotNull { entry ->
        if (!entry.isValid || entry.isSymbolicLink) return@mapNotNull null
        if (!entry.isDirectory && !entry.isFile) return@mapNotNull null
        val safeName = sanitizeRemoteEntryName(entry.name) ?: return@mapNotNull null
        val modified = runCatching { entry.timestampInstant?.toEpochMilli() }.getOrNull()
        FtpRemoteEntry(
            path = joinFtpPath(normalizedParent, safeName),
            name = safeName,
            isDirectory = entry.isDirectory,
            size = if (entry.isDirectory) 0L else entry.size.coerceAtLeast(0L),
            lastModifiedMillis = modified,
        )
    }.sortedWith(compareBy<FtpRemoteEntry>({ !it.isDirectory }, { it.name.lowercase() }))
}

class FTPClient(
    val host: String,
    val port: Int,
    private val user: String?,
    private val pass: String?,
    ftps: Boolean = true,
    explicit: Boolean = false,
    val defaultWorkdir: String? = null
) {
    companion object {
        fun fromConnectionString(connectionString: String): FTPClient {
            val match = RegexCollection.ftpConnectionStringRegex.matchEntire(connectionString)
            if (match == null) {
                val exception = Exception("Failed to parse connection string!")
                Log.e("FTPClient from connection string: $connectionString", exception, printStack = false)
                throw exception
            }

            return FTPClient(
                match.groups["host"]!!.value,
                match.groups["port"]?.value?.toIntOrNull() ?: 21,
                match.groups["user"]?.value,
                match.groups["pass"]?.value,
                match.groups["connection"]!!.value.contains("s", true),
                match.groups["connection"]!!.value.contains("es", true),
                match.groups["path"]?.value
            )
        }
    }

    private val client: FTPC = if (ftps) FTPSC(!explicit) else FTPC()

    fun connect(): FTPClient? {
        val config = FTPClientConfig()
        config.serverTimeZoneId = "Europe/Berlin" // TODO: Make the user able to configure that somehow
        client.controlEncoding = "UTF-8"
        client.connectTimeout = 15_000
        client.defaultTimeout = 30_000
        client.setDataTimeout(Duration.ofSeconds(30))
        client.setControlKeepAliveTimeout(Duration.ofSeconds(60))
        client.configure(config)

        try {
            client.connect(host, port)
            client.enterLocalPassiveMode()
            if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
                if (!client.login(user, pass)) {
                    Log.e("FTPClient at: $host") { "Failed to login!" }
                    safeDisconnect()
                    return null
                }
            }
            if (client is FTPSC) {
                client.execPBSZ(0)
                client.execPROT("P")
            }
            client.setFileType(FTP.BINARY_FILE_TYPE)
            if (!defaultWorkdir.isNullOrBlank() && !client.changeWorkingDirectory(defaultWorkdir))
                Log.e("FTPClient at: $host") { "Could not change into work directory!" }
            return this
        } catch (ex: Exception) {
            Log.e("FTPClient at: $host", ex) { "Some other error occurred connecting to the FTP Server!" }
            safeDisconnect()
        }
        return null
    }

    fun isConnected(): Boolean = client.isConnected
    fun keepAlive(): Boolean = runCatching { client.sendNoOp() }.getOrDefault(false)
    fun disconnect() = client.disconnect()
    fun safeDisconnect() {
        runCatching {
            if (client.isConnected) {
                runCatching { client.logout() }
                client.disconnect()
            }
        }
    }

    fun listDirectories() = client.listDirectories()
    fun listDirectories(path: String) = client.listDirectories(path)
    fun listFiles() = client.listFiles()
    fun listFiles(path: String) = client.listFiles(path)
    fun printWorkingDirectory() = client.printWorkingDirectory()
    fun changeWorkingDirectory(path: String) = client.changeWorkingDirectory(path)

    fun listEntries(remoteDir: String): List<FtpRemoteEntry> {
        val normalized = normalizeFtpPath(remoteDir)
        if (!client.changeWorkingDirectory(normalized)) {
            throw IOException("Could not open remote directory '$normalized': ${client.replyString?.trim().orEmpty()}")
        }
        return filterFtpEntries(normalized, client.listFiles())
    }

    fun downloadFile(remote: String, target: File, targetSize: Long) {
        val out = LimitedOutputStream(target, targetSize)
        client.retrieveFile(remote, out)
        out.close()
        Log.i("FTPClient at: $host") { "Downloaded file: ${target.name}" }
    }

    suspend fun downloadFileWithProgress(
        remotePath: String,
        target: File,
        expectedSize: Long = -1L,
        rateLimitBytesPerSec: Double = DEFAULT_FTP_RATE_LIMIT_BYTES_PER_SEC,
        onProgress: (bytesTransferred: Long) -> Unit = {},
    ): Long = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val normalizedRemote = normalizeFtpPath(remotePath)
        val parentDir = target.parentFile ?: throw IOException("Target file has no parent directory: ${target.path}")
        if (!parentDir.exists() && !parentDir.mkdirs() && !parentDir.isDirectory) {
            throw IOException("Could not create destination directory: ${parentDir.absolutePath}")
        }
        val partFile = File(parentDir, ".${target.name}.part")
        if (partFile.exists()) partFile.delete()

        val rateLimiter = rateLimitBytesPerSec.takeIf { it > 0.0 }?.let { RateLimiter.create(it) }
        val buffer = ByteArray(64 * 1024)
        var totalRead = 0L

        val input = client.retrieveFileStream(normalizedRemote)
            ?: throw IOException("Failed to start download for '$normalizedRemote': ${client.replyString?.trim().orEmpty()}")

        val cancelled = AtomicBoolean(false)
        val cancelHook = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                cancelled.set(true)
                runCatching { input.close() }
                runCatching { client.abort() }
            }
        }

        try {
            input.use { stream ->
                BufferedOutputStream(FileOutputStream(partFile), buffer.size).use { out ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = stream.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            rateLimiter?.acquire(read)
                            coroutineContext.ensureActive()
                            out.write(buffer, 0, read)
                            totalRead += read
                            onProgress(totalRead)
                        }
                    }
                    out.flush()
                }
            }
            coroutineContext.ensureActive()
            if (!client.completePendingCommand()) {
                throw IOException("FTP server did not confirm transfer of '$normalizedRemote': ${client.replyString?.trim().orEmpty()}")
            }
            if (expectedSize > 0L && totalRead != expectedSize) {
                Log.w("FTPClient at: $host") {
                    "Downloaded size mismatch for ${target.name}: got $totalRead bytes, expected $expectedSize bytes"
                }
            }
            Files.move(partFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Log.i("FTPClient at: $host") { "Downloaded file: ${target.name} ($totalRead bytes)" }
            totalRead
        } catch (ex: Throwable) {
            runCatching { partFile.delete() }
            if (cancelled.get()) {
                throw CancellationException("FTP download cancelled")
            }
            throw ex
        } finally {
            cancelHook.dispose()
        }
    }
}
