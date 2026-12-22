package com.example.linkgrab

import android.net.Uri

object LinkParser {
    private val urlRegex = Regex("""(?i)(?:\bmagnet:\?|\b(?:https?://|www\.))[^\s<>"'“”]+""")

    private val videoExt = setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "m4v", "3gp", "ts")
    private val audioExt = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma")

    /**
     * Pulls every URL out of free text. Works for a single link, a pasted list
     * (one per line, or mixed with other text) and the contents of a .txt file.
     */
    fun extract(text: String): List<String> =
        urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ';', ')', ']', '}', '!', '?') }
            .map { if (it.startsWith("www.", ignoreCase = true)) "https://$it" else it }
            .map { tidy(it) }
            .filter { isMagnet(it) || Uri.parse(it).host?.contains('.') == true }
            .distinct()
            .toList()

    private val tracking = Regex("^(utm_.*|si|igsh|igshid|fbclid|gclid|feature|pp|ref|ref_src|t|s)$", RegexOption.IGNORE_CASE)

    /**
     * An identity for "the same link", so small differences don't count as a new link:
     * youtu.be vs youtube.com, m./www., tracking parameters, a trailing slash.
     */
    fun key(url: String): String {
        if (isMagnet(url)) {
            val (magnet, index) = splitMagnet(url)
            val hash = Regex("xt=urn:btih:([^&#]+)", RegexOption.IGNORE_CASE).find(magnet)?.groupValues?.get(1)
                ?.lowercase() ?: magnet
            return if (url.contains("#file=")) "magnet:$hash#$index" else "magnet:$hash"
        }
        val uri = Uri.parse(url)
        val host = (uri.host ?: return url.trim()).lowercase()
            .removePrefix("www.").removePrefix("m.").removePrefix("music.")
        val segs = uri.pathSegments
        if (host == "youtu.be" && segs.isNotEmpty()) return "yt:" + segs[0]
        if (host.endsWith("youtube.com")) {
            uri.getQueryParameter("v")?.let { return "yt:$it" }
            if (segs.size >= 2 && segs[0] in setOf("shorts", "live", "embed", "v")) return "yt:" + segs[1]
        }
        if (host == "instagr.am" || host.endsWith("instagram.com")) {
            val i = segs.indexOfFirst { it in setOf("p", "reel", "reels", "tv") }
            if (i >= 0 && i + 1 < segs.size) return "ig:" + segs[i + 1]
        }
        val query = uri.queryParameterNames.filterNot { tracking.matches(it) }.sorted()
            .joinToString("&") { n -> n + "=" + uri.getQueryParameters(n).joinToString(",") }
        val path = (uri.path ?: "").trimEnd('/')
        return host + path + (if (query.isNotEmpty()) "?$query" else "")
    }

    fun isMagnet(url: String): Boolean = url.startsWith("magnet:", ignoreCase = true)

    /** A magnet entry in the list carries its file number after "#file=". Returns (magnet, file index). */
    fun splitMagnet(url: String): Pair<String, Int> =
        url.substringBefore("#file=") to (url.substringAfter("#file=", "0").toIntOrNull() ?: 0)

    fun isInstagram(url: String): Boolean =
        Uri.parse(url).host?.lowercase()?.let { it == "instagr.am" || it.endsWith("instagram.com") } == true

    /** Drops tracking parameters (?igsh=...) from Instagram links and fixes /reels/ links. */
    private fun tidy(url: String): String {
        if (!isInstagram(url)) return url
        return url.substringBefore('?').substringBefore('#').replace("/reels/", "/reel/")
    }

    /** Turns Instagram's usual refusals into something understandable. */
    fun friendlyError(url: String, message: String?): String? {
        if (!isInstagram(url)) return null
        val m = message.orEmpty()
        return if (Regex("login|rate-limit|empty media|private|checkpoint|not available|cookies", RegexOption.IGNORE_CASE).containsMatchIn(m))
            "Instagram wouldn't share this video. Only public posts work, and Instagram sometimes blocks requests. Try again later, or tap Update engine."
        else null
    }

    private fun extensionOf(url: String): String =
        Uri.parse(url).lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()

    /**
     * A plain file link can be fetched directly. Anything else (a page URL such as
     * a video site) goes through yt-dlp. Audio mode on a video file also needs
     * yt-dlp/ffmpeg to extract the audio track.
     */
    fun useDirect(url: String, mode: Mode): Boolean {
        val ext = extensionOf(url)
        return when {
            ext in audioExt -> true
            ext in videoExt -> mode == Mode.VIDEO
            else -> false
        }
    }
}
