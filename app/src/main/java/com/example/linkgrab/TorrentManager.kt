package com.example.linkgrab

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.file_progress_flags_t
import org.libtorrent4j.swig.settings_pack
import java.io.File

/**
 * Magnet links: reads the file list from the swarm (metadata only), then downloads just the files
 * the user picked. One libtorrent session is shared by all downloads and torrents are dropped as
 * soon as none of their files are wanted any more, so nothing is uploaded afterwards.
 */
object TorrentManager {
    class TFile(val index: Int, val path: String, val size: Long)
    class Meta(val name: String, val files: List<TFile>)

    // Several well-known starting points for the DHT (the tracker-less peer network).
    private const val BOOTSTRAP =
        "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881," +
            "dht.libtorrent.org:25401,dht.aelitis.com:6881"

    // Public trackers added to every magnet, so peers are found even when the DHT is slow.
    private val PUBLIC_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
    )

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
            val sp = SettingsPack()
            sp.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), BOOTSTRAP)
            sp.setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
            sp.setInteger(settings_pack.int_types.connections_limit.swigValue(), 200)
            it.start(SessionParams(sp))
            session = it
        }
    }

    /** Waits (up to ~20 s) until the DHT knows some nodes, so a lookup has somewhere to start. */
    private fun waitForDht(s: SessionManager) {
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) {
            if (runCatching { s.stats().dhtNodes() >= 10 }.getOrDefault(false)) return
            Thread.sleep(500)
        }
    }

    /** The magnet's own trackers plus the public ones. */
    private fun trackersOf(magnet: String): List<String> {
        val own = Regex("[?&]tr=([^&#]+)").findAll(magnet).map { Uri.decode(it.groupValues[1]) }.toList()
        return (own + PUBLIC_TRACKERS).distinct()
    }

    private fun withTrackers(magnet: String): String {
        val own = Regex("[?&]tr=([^&#]+)").findAll(magnet).map { Uri.decode(it.groupValues[1]) }.toSet()
        return magnet + PUBLIC_TRACKERS.filter { it !in own }.joinToString("") { "&tr=" + Uri.encode(it) }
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
        val s = session()
        waitForDht(s)
        val tmp = File(app.cacheDir, "magnet").apply { mkdirs() }
        val data = s.fetchMagnet(withTrackers(magnet), 150, tmp)
        if (data == null || data.isEmpty()) {
            error(
                "Couldn't reach anyone sharing this torrent. It may have no seeders right now, " +
                    "or this network may block torrents. Try mobile data, or retry later."
            )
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

    private fun progressOf(h: TorrentHandle, index: Int): Long =
        h.fileProgress(file_progress_flags_t())[index]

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
            // The saved file list has no trackers, so add them back for finding peers.
            trackersOf(magnet).forEach { url -> runCatching { h.addTracker(AnnounceEntry(url)) } }
            runCatching { h.forceReannounce() }
            runCatching { h.forceDHTAnnounce() }

            var lastGain = System.currentTimeMillis()
            var best = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val done = progressOf(h, fileIndex)
                onProgress(done, size)
                if (done >= size) {
                    // Give the last piece a moment to be checked, then make sure it still counts as complete.
                    delay(2000)
                    if (progressOf(h, fileIndex) >= size) break
                }
                if (done > best) {
                    best = done
                    lastGain = System.currentTimeMillis()
                }
                if (System.currentTimeMillis() - lastGain > 300_000) {
                    error("No peers are sending this file right now. Try again later.")
                }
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
