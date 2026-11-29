import moe.styx.downloader.ftp.filterFtpEntries
import moe.styx.downloader.ftp.joinFtpPath
import moe.styx.downloader.ftp.normalizeFtpPath
import moe.styx.downloader.ftp.sanitizeRemoteEntryName
import org.apache.commons.net.ftp.FTPFile
import java.util.Calendar
import kotlin.test.*

class FtpClientTests {
    @Test
    fun normalizesAndJoinsFtpPathsSafely() {
        assertEquals("/", normalizeFtpPath(""))
        assertEquals("/", normalizeFtpPath("   /  "))
        assertEquals("/FTP-Zugang Server/Show", normalizeFtpPath("FTP-Zugang Server\\Show/"))
        assertEquals("/Shows/Season 1", normalizeFtpPath("/Shows/Foo/../Season 1/./"))
        assertEquals("/", normalizeFtpPath("/../../.."))

        assertEquals("/Show", joinFtpPath("/", "Show"))
        assertEquals("/FTP-Zugang Server/Show [2026]", joinFtpPath("/FTP-Zugang Server/", "/Show [2026]/"))
    }

    @Test
    fun sanitizesRemoteEntryNamesAgainstTraversal() {
        assertEquals("Episode 01.mkv", sanitizeRemoteEntryName("Episode 01.mkv"))
        assertNull(sanitizeRemoteEntryName(null))
        assertNull(sanitizeRemoteEntryName(""))
        assertNull(sanitizeRemoteEntryName("."))
        assertNull(sanitizeRemoteEntryName(".."))
        assertNull(sanitizeRemoteEntryName("../evil.mkv"))
        assertNull(sanitizeRemoteEntryName("sub/file.mkv"))
        assertNull(sanitizeRemoteEntryName("sub\\file.mkv"))
    }

    @Test
    fun filtersSortsAndMapsFtpEntries() {
        fun makeFile(name: String, type: Int, size: Long = 0L): FTPFile = FTPFile().apply {
            this.name = name
            this.type = type
            this.size = size
            this.timestamp = Calendar.getInstance().apply { timeInMillis = 1_700_000_000_000L }
        }

        val raw = arrayOf(
            makeFile(".", FTPFile.DIRECTORY_TYPE),
            makeFile("..", FTPFile.DIRECTORY_TYPE),
            makeFile("link", FTPFile.SYMBOLIC_LINK_TYPE),
            makeFile("ep02.mkv", FTPFile.FILE_TYPE, 2048L),
            makeFile("Extras", FTPFile.DIRECTORY_TYPE),
            makeFile("ep01.mkv", FTPFile.FILE_TYPE, 1024L),
            makeFile("alpha", FTPFile.DIRECTORY_TYPE),
        )

        val entries = filterFtpEntries("/Shows/Test", raw)
        assertEquals(listOf("alpha", "Extras", "ep01.mkv", "ep02.mkv"), entries.map { it.name })
        assertTrue(entries[0].isDirectory)
        assertEquals("/Shows/Test/alpha", entries[0].path)
        assertFalse(entries[2].isDirectory)
        assertEquals(1024L, entries[2].size)
        assertEquals(1_700_000_000_000L, entries[2].lastModifiedMillis)
    }
}
