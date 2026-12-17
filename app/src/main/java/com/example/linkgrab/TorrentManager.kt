package com.example.linkgrab

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import java.io.File

/**
 * Magnet links: reads the file list from the swarm (metadata only), then downloads just the files
 * the user picked. One libtorrent session is shared by all downloads and torrents are dropped as
 * soon as none of their files are wanted any more, so nothing is uploaded afterwards.
 */
object TorrentManager {
    class TFile(val index: Int, val path: String, val size: Long)
    class Meta(val name: String, val files: List<TFile>)

    private lateinit var app: Context
    private lateinit var infoDir: File
    private val lock = Any()
    private var session: SessionManager? = null
    private val wanted = HashMap<String, MutableSet<Int>>() // info hash -> file indexes in use

    fun init(context: Context) {
        app = context.applicationContext
        infoDir = File(app.filesDir, "torrents").apply { mkdirs() }
    }

    private fun session(): SessionManager = synchronized(lock) {
        session ?: SessionManager().also {
            it.start()
            session = it
        }
    }

    private fun key(magnet: String): String {
        val xt = Regex("xt=urn:btih:([^&#]+)", RegexOption.IGNORE_CASE).find(magnet)?.groupValues?.get(1)
            ?: error("This doesn't look like a valid magnet link")
        return xt.lowercase().replace(Regex("[^a-z0-9]"), "_")
    }

    /** The torrent's metadata, from the saved copy or (first time) from other peers. */
    fun torrentInfo(magnet: String): TorrentInfo {
        val cache = File(infoDir, key(magnet) + ".torrent")
        if (cache.exists()) {
            runCatching { return TorrentInfo.bdecode(cache.readBytes()) }
        }
        val data = session().fetchMagnet(magnet, 90, File(app.cacheDir, "magnet").apply { mkdirs() })
        if (data == null || data.isEmpty()) {
            error("No peers answered, so the file list couldn't be read. Try again later.")
        }
        cache.writeBytes(data)
        return TorrentInfo.bdecode(data)
    }

    fun meta(magnet: String): Meta {
        val ti = torrentInfo(magnet)
        val fs = ti.files()
        return Meta(ti.name(), (0 until fs.numFiles()).map { TFile(it, fs.filePath(it), fs.fileSize(it)) })
    }

    private fun applyPriorities(handle: TorrentHandle, count: Int, hex: String) {
        val set = wanted[hex].orEmpty()
        handle.prioritizeFiles(Array(count) { if (it in set) Priority.values().last() else Priority.IGNORE })
    }

    /**
     * Downloads one file of the torrent and copies it into [destDir]. [onProgress] gets
     * (bytes done, file size) about once a second.
     */
    suspend fun downloadFile(
        magnet: String,
        fileIndex: Int,
        destDir: File,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val ti = torrentInfo(magnet)
        val s = session()
        val hash = ti.infoHash()
        val hex = hash.toHex()
        val fs = ti.files()
        val count = fs.numFiles()
        val size = fs.fileSize(fileIndex)
        val saveDir = File(app.cacheDir, "torrent/${key(magnet)}").apply { mkdirs() }

        synchronized(lock) { wanted.getOrPut(hex) { HashSet() }.add(fileIndex) }
        var handle: TorrentHandle? = null
        try {
            handle = s.find(hash)
            if (handle == null) {
                s.download(ti, saveDir)
                var waited = 0
                while (handle == null && waited < 100) {
                    delay(100)
                    handle = s.find(hash)
                    waited++
                }
            }
            val h = handle ?: error("Couldn't start the torrent")
            synchronized(lock) { applyPriorities(h, count, hex) }

            var lastGain = System.currentTimeMillis()
            var best = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val done = h.fileProgress(org.libtorrent4j.swig.file_progress_flags_t())[fileIndex]
                onProgress(done, size)
                if (done >= size) {
                    // Give the last piece a moment to be checked, then make sure it still counts as complete.
                    delay(2000)
                    if (h.fileProgress(org.libtorrent4j.swig.file_progress_flags_t())[fileIndex] >= size) break
                }
                if (done > best) {
                    best = done
                    lastGain = System.currentTimeMillis()
                }
                val stalled = System.currentTimeMillis() - lastGain
                if (stalled > 300_000) error("No peers are sending this file right now. Try again later.")
                delay(1000)
            }

            val src = File(saveDir, fs.filePath(fileIndex))
            destDir.mkdirs()
            val dest = File(destDir, src.name)
            src.copyTo(dest, overwrite = true)
            return dest
        } finally {
            val h = handle
            synchronized(lock) {
                val set = wanted[hex]
                set?.remove(fileIndex)
                if (h != null) {
                    runCatching {
                        if (set == null || set.isEmpty()) {
                            wanted.remove(hex)
                            s.remove(h, SessionHandle.DELETE_FILES)
                            saveDir.deleteRecursively()
                        } else {
                            applyPriorities(h, count, hex)
                        }
                    }
                }
            }
        }
    }
}
