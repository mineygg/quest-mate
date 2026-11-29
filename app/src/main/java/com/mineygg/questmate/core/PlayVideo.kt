@file:Suppress("DEPRECATION")

package com.mineygg.questmate.core

/**
 * PlayVideo — isolated HLS fetch loop (pure JVM / Android, no dependencies).
 *
 * Ported from the hls.js 1.6.12 bundle (video-play.js). It issues the same requests hls.js would
 * (master/media playlists, keys, EXT-X-MAP init segments, byte-range segments, live reloads, ABR
 * level switches, retry/backoff) and DISCARDS every response body as it streams in: bodies are
 * read through a fixed 16 KB buffer, counted, and dropped. Nothing is buffered, decrypted or
 * handed out; [Listener.onSegment] only receives metadata.
 *
 * Threading: one background thread; callbacks run on it.
 *
 * Pluggable pieces: [Config.transport] (default: HttpURLConnection) and [Config.playhead] (when set,
 * fetching pauses while more than [Config.maxBufferSec] seconds are already fetched ahead of it,
 * which is what hls.js's maxBufferLength does for a real player).
 */

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class PlayVideo(
    private val config: Config = Config(),
    private val listener: Listener
) {
    // ───────────────────────────── public API ─────────────────────────────

    data class Config(
        val headers: Map<String, String> = emptyMap(),
        /** true: ABR switches levels. false: pick once at start, then stay (or use [setLevel]). */
        val autoLevel: Boolean = true,
        val maxBitrate: Int = Int.MAX_VALUE,
        val maxHeight: Int = Int.MAX_VALUE,
        /** VOD start offset in seconds. */
        val startPosition: Double = 0.0,
        /** Live: start this many segments behind the playlist edge (hls.js liveSyncDurationCount). */
        val liveSyncDurationCount: Int = 3,
        /** Where requests go out. null = HttpURLConnection. */
        val transport: Transport? = null,
        /** Current playback position in seconds. When set, VOD fetching stays at most [maxBufferSec] ahead of it. */
        val playhead: (() -> Double)? = null,
        /** hls.js maxBufferLength. The effective cap is max(8 * maxBufferBytes / levelBitrate, maxBufferSec), at most [maxMaxBufferSec]. */
        val maxBufferSec: Double = 30.0,
        val maxBufferBytes: Double = 60_000_000.0,
        val maxMaxBufferSec: Double = 600.0,
        /** Skip levels above this FRAME-RATE (hls.js drops levels with frameRate > max(display rate, 30)). */
        val maxFrameRate: Double = Double.MAX_VALUE,
        /** hls.js testBandwidth: the first fragment comes from the lowest level and is fetched again at the level chosen from it. */
        val testBandwidth: Boolean = false,
        /** Random idle time between fragment loads (VOD, from the 3rd real fragment on). null = none. */
        val fragGapMs: LongRange? = null,
        val manifestTimeoutMs: Int = 20_000,
        val fragTimeoutMs: Int = 120_000,
        // hls.js fragLoadPolicy defaults
        val timeoutRetries: Int = 4,
        val errorRetries: Int = 6,
        val retryDelayMs: Long = 1_000,
        val maxRetryDelayMs: Long = 8_000,
        /** Bandwidth assumed before the first segment is measured (bits/s). */
        val defaultBandwidthEstimate: Double = 500_000.0
    )

    enum class State {
        IDLE,
        LOADING_MANIFEST,
        LOADING_KEY,
        LOADING_FRAGMENT,
        WAITING_RETRY,
        WAITING_LIVE,
        BUFFER_FULL,
        ENDED,
        ERROR,
        STOPPED
    }

    class Level(
        val index: Int,
        val url: String,
        val bitrate: Int,
        val width: Int,
        val height: Int,
        val codecs: String?,
        val frameRate: Double = 0.0
    )

    /** Sends one GET. [headers] already contain Range when needed. Throw IOException on network failure. */
    fun interface Transport {
        fun open(url: String, headers: Map<String, String>, timeoutMs: Int): Reply
    }

    /** An open response. [body] is only read when [code] is 2xx. [cancel] must be safe from any thread. */
    interface Reply : Closeable {
        val code: Int
        val body: InputStream
        fun cancel()
    }

    /** Metadata of a segment that was fetched and thrown away. */
    class SegmentInfo(
        val sn: Int,
        val level: Int,
        val start: Double,
        val duration: Double,
        /** Bytes read from the wire for this segment (full body if the server ignored Range). */
        val bytes: Long,
        val tookMs: Long,
        /** true on first segment, after a seek, a live-window jump, or EXT-X-DISCONTINUITY. */
        val discontinuity: Boolean
    )

    enum class ErrorType { MANIFEST_LOAD, LEVEL_LOAD, KEY_LOAD, FRAG_LOAD, PARSE, UNSUPPORTED, OTHER }

    /** [fatal] = false: a failed attempt that is being retried. true: loading has stopped. */
    data class PlayError(
        val type: ErrorType,
        val fatal: Boolean,
        val message: String,
        val httpCode: Int? = null,
        val cause: Throwable? = null
    )

    interface Listener {
        fun onSegment(segment: SegmentInfo) {}
        fun onManifest(levels: List<Level>) {}
        fun onLevelSwitched(level: Level) {}
        fun onStateChanged(state: State) {}
        fun onEnded() {}
        fun onError(error: PlayError) {}
    }

    @Volatile var state = State.IDLE
        private set

    @Volatile var levels: List<Level> = emptyList()
        private set

    @Volatile var currentLevel = -1
        private set

    /** Start (or restart). [url] may be a master or a media playlist. */
    fun start(url: String) {
        stop()
        val r = Run(url)
        run = r
        r.thread.start()
    }

    fun stop() {
        val r = run ?: return
        run = null
        r.abort()
        state = State.STOPPED
        listener.onStateChanged(State.STOPPED)
    }

    /** VOD only. Takes effect after the segment currently in flight. */
    fun seekTo(seconds: Double) {
        pendingSeek = seconds
    }

    /** Force a level index, or -1 to hand control back to ABR. */
    fun setLevel(index: Int) {
        forcedLevel = index
    }

    // ───────────────────────────── internals ─────────────────────────────

    private class Init(val url: String, val from: Long, val to: Long) {
        val id get() = "$url#$from-$to"
    }
    private class Fragment(
        val sn: Int,
        val cc: Int,
        val url: String,
        val duration: Double,
        var start: Double,
        val from: Long,
        val to: Long,
        val keyUri: String?,
        val init: Init?
    ) {
        val end get() = start + duration
    }
    private class Media(val startSn: Int, val targetDuration: Int, val live: Boolean, val fragments: List<Fragment>) {
        val endSn get() = startSn + fragments.size - 1
        val end get() = fragments.lastOrNull()?.end ?: 0.0
    }
    private class HttpException(val code: Int) : IOException("HTTP $code")
    private class PlayException(val error: PlayError) : RuntimeException(error.message)
    private class Cancelled : RuntimeException()

    private object UrlConnectionTransport : Transport {
        override fun open(url: String, headers: Map<String, String>, timeoutMs: Int): Reply {
            val c = URL(url).openConnection() as? HttpURLConnection
                ?: throw PlayException(PlayError(ErrorType.UNSUPPORTED, true, "Only http(s) URLs are supported: $url"))
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val status = try {
                c.responseCode
            } catch (e: Exception) {
                c.disconnect()
                throw e
            }
            return object : Reply {
                override val code = status
                override val body: InputStream get() = c.inputStream
                override fun cancel() = c.disconnect()
                override fun close() {}
            }
        }
    }

    /** Duration-weighted EWMA, as in hls.js EwmaBandWidthEstimator. */
    private class Ewma(halfLife: Double) {
        private val alpha = exp(ln(0.5) / halfLife)
        private var estimate = 0.0
        var weight = 0.0
            private set
        fun sample(w: Double, v: Double) {
            val adj = alpha.pow(w)
            estimate = v * (1 - adj) + adj * estimate
            weight += w
        }
        fun get() = estimate / (1 - alpha.pow(weight))
    }

    @Volatile private var run: Run? = null

    @Volatile private var forcedLevel = -1

    @Volatile private var pendingSeek = Double.NaN

    private inner class Run(val url: String) : Runnable {
        val thread = Thread(this, "PlayVideo").apply { isDaemon = true }

        @Volatile var cancelled = false

        @Volatile var reply: Reply? = null

        val fetchedKeys = HashSet<String>() // each key / init segment is requested once, like hls.js caches them
        val fetchedInits = HashSet<String>()
        val buf = ByteArray(16 * 1024)
        val fast = Ewma(3.0)
        val slow = Ewma(9.0)
        var current = -1
        var lastSn = -1
        var lastEnd = config.startPosition
        var lastCc = Int.MIN_VALUE
        var jumped = true
        var probePending = config.testBandwidth
        var delivered = 0

        fun abort() {
            cancelled = true
            reply?.cancel()
            thread.interrupt()
        }
        fun active() {
            if (cancelled) throw Cancelled()
        }
        fun setState(s: State) {
            if (!cancelled) {
                state = s
                listener.onStateChanged(s)
            }
        }

        override fun run() {
            try {
                loop()
            } catch (e: Cancelled) {
            } catch (e: PlayException) {
                fail(e.error)
            } catch (e: Throwable) {
                fail(PlayError(ErrorType.OTHER, true, e.toString(), cause = e))
            }
        }

        fun fail(err: PlayError) {
            if (cancelled) return
            state = State.ERROR
            listener.onStateChanged(State.ERROR)
            listener.onError(err.copy(fatal = true))
        }

        fun sleep(ms: Long) {
            try {
                if (ms > 0) Thread.sleep(ms)
            } catch (e: InterruptedException) {
                throw Cancelled()
            }
            active()
        }

        // ── main loop ──────────────────────────────────────────────────────

        fun loop() {
            val text = retrying(ErrorType.MANIFEST_LOAD, State.LOADING_MANIFEST, "manifest") {
                String(fetchBytes(url, config.manifestTimeoutMs), Charsets.UTF_8)
            }
            var m: Media
            if (MEDIA_TAG.containsMatchIn(text)) {
                levels = listOf(Level(0, url, 0, 0, 0, null))
                listener.onManifest(levels)
                current = 0
                m = parseMedia(text, url)
            } else {
                levels = parseMaster(text, url)
                listener.onManifest(levels)
                current = desiredLevel()
                m = loadMedia(current, null)
            }
            currentLevel = current
            listener.onLevelSwitched(levels[current])

            var waitMs = m.targetDuration * 1000L
            while (true) {
                active()

                val want = desiredLevel()
                if (want != current) {
                    m = loadMedia(want, m)
                    current = want
                    currentLevel = want
                    listener.onLevelSwitched(levels[want])
                }

                val frag = next(m)
                if (frag == null) {
                    if (!m.live) {
                        setState(State.ENDED)
                        listener.onEnded()
                        return
                    }
                    setState(State.WAITING_LIVE)
                    sleep(waitMs)
                    val fresh = loadMedia(current, m)
                    // hls.js: reload at targetduration, half of it when the playlist did not advance
                    waitMs = if (fresh.endSn > m.endSn) fresh.targetDuration * 1000L else fresh.targetDuration * 500L
                    m = fresh
                    continue
                }
                fetchFragment(frag, m)
            }
        }

        fun next(m: Media): Fragment? {
            val seek = pendingSeek
            if (!seek.isNaN()) {
                pendingSeek = Double.NaN
                if (!m.live) {
                    lastEnd = max(0.0, seek)
                    jumped = true
                }
            }
            if (m.live) {
                var sn = if (lastSn < 0) m.startSn + max(0, m.fragments.size - config.liveSyncDurationCount) else lastSn + 1
                if (sn < m.startSn) {
                    sn = m.startSn
                    jumped = true
                } // fell out of the live window
                return if (sn > m.endSn) null else m.fragments[sn - m.startSn]
            }
            return m.fragments.firstOrNull { it.end > lastEnd + EPS }
        }

        /** hls.js getMaxBufferLength(levelBitrate). */
        fun maxBuffer(): Double {
            val b = levels[current].bitrate
            val len = if (b > 0) max(8 * config.maxBufferBytes / b, config.maxBufferSec) else config.maxBufferSec
            return min(len, config.maxMaxBufferSec)
        }

        fun fetchFragment(f: Fragment, m: Media) {
            // Like a player: don't run further ahead of the playhead than the buffer allows.
            val ph = config.playhead
            if (ph != null && !m.live) {
                while (lastEnd - ph() >= maxBuffer()) {
                    setState(State.BUFFER_FULL)
                    sleep(250)
                }
            }
            val gap = config.fragGapMs
            if (gap != null && !m.live && delivered >= 2) {
                sleep(gap.first + (Math.random() * (gap.last - gap.first + 1)).toLong())
            }
            val probe = probePending && levels.size > 1 && !m.live
            probePending = false
            val resumeAt = lastEnd
            f.init?.let { fetchInit(it) }
            f.keyUri?.let { fetchKey(it) }

            val bytes = retrying(ErrorType.FRAG_LOAD, State.LOADING_FRAGMENT, "fragment ${f.sn}") {
                drain(f.url, config.fragTimeoutMs, f.from, f.to)
            }
            val tookMs = lastDrainMs
            val bps = 8000.0 * bytes / tookMs
            fast.sample(tookMs / 1000.0, bps)
            slow.sample(tookMs / 1000.0, bps)

            val disc = jumped || f.cc != lastCc
            if (!probe) delivered++
            lastSn = f.sn
            lastEnd = f.end
            lastCc = f.cc
            jumped = false

            active()
            listener.onSegment(SegmentInfo(f.sn, current, f.start, f.duration, bytes, tookMs, disc))
            // A bandwidth-test fragment is not buffered: the same position is fetched again at the chosen level.
            if (probe) {
                lastEnd = resumeAt
                jumped = true
            }
        }

        // ── loading helpers ────────────────────────────────────────────────

        fun loadMedia(level: Int, old: Media?): Media {
            val l = levels[level]
            val text = retrying(ErrorType.LEVEL_LOAD, State.LOADING_MANIFEST, "level ${l.index}") {
                String(fetchBytes(l.url, config.manifestTimeoutMs), Charsets.UTF_8)
            }
            return align(old, parseMedia(text, l.url))
        }

        /** Keep the live timeline continuous across reloads / level switches (matched by sequence number). */
        fun align(old: Media?, fresh: Media): Media {
            if (old == null || !old.live || fresh.fragments.isEmpty()) return fresh
            val bySn = old.fragments.associateBy { it.sn }
            val common = fresh.fragments.firstOrNull { bySn.containsKey(it.sn) }
            val delta = if (common != null) {
                bySn.getValue(common.sn).start - common.start
            } else {
                old.end - fresh.fragments.first().start
            }
            if (delta != 0.0) fresh.fragments.forEach { it.start += delta }
            return fresh
        }

        fun fetchKey(uri: String) {
            if (!fetchedKeys.add(uri)) return
            try {
                retrying(ErrorType.KEY_LOAD, State.LOADING_KEY, "key") { drain(uri, config.manifestTimeoutMs) }
            } catch (e: Throwable) {
                fetchedKeys.remove(uri)
                throw e
            }
        }

        fun fetchInit(i: Init) {
            if (!fetchedInits.add(i.id)) return
            try {
                retrying(ErrorType.FRAG_LOAD, State.LOADING_FRAGMENT, "init segment") {
                    drain(i.url, config.fragTimeoutMs, i.from, i.to)
                }
            } catch (e: Throwable) {
                fetchedInits.remove(i.id)
                throw e
            }
        }

        fun desiredLevel(): Int {
            val lv = levels
            if (lv.size == 1) return 0
            val forced = forcedLevel
            if (forced in lv.indices) return forced
            if (!config.autoLevel && current >= 0) return current
            val allowed = lv.indices.filter {
                lv[it].bitrate <= config.maxBitrate && lv[it].height <= config.maxHeight && lv[it].frameRate <= config.maxFrameRate
            }.ifEmpty { listOf(0) }
            if (current < 0 && config.testBandwidth) return allowed.first()
            val bw = if (fast.weight < 0.001) config.defaultBandwidthEstimate else min(fast.get(), slow.get())
            for (i in allowed.asReversed()) {
                val factor = if (i > current) ABR_UP_FACTOR else ABR_DOWN_FACTOR
                if (lv[i].bitrate <= bw * factor) return i
            }
            return allowed.first()
        }

        // ── HTTP + retry ───────────────────────────────────────────────────

        var lastDrainMs = 1L

        /** GET, stream the body through [buf], return the number of bytes read. Nothing is kept. */
        fun drain(u: String, timeoutMs: Int, from: Long = -1, to: Long = -1): Long {
            var total = 0L
            request(u, timeoutMs, from, to) { stream ->
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    active()
                }
            }
            return total
        }

        /** Only for playlists (small, must be parsed). */
        fun fetchBytes(u: String, timeoutMs: Int): ByteArray {
            var out = ByteArray(0)
            request(u, timeoutMs, -1, -1) { out = it.readBytes() }
            return out
        }

        fun request(u: String, timeoutMs: Int, from: Long, to: Long, body: (InputStream) -> Unit) {
            active()
            val h = LinkedHashMap(config.headers)
            if (from >= 0) h["Range"] = "bytes=$from-${to - 1}"
            val t0 = System.nanoTime()
            val r = (config.transport ?: UrlConnectionTransport).open(u, h, timeoutMs)
            reply = r
            try {
                if (r.code !in 200..299) throw HttpException(r.code)
                r.body.use(body)
                lastDrainMs = max(1L, (System.nanoTime() - t0) / 1_000_000)
            } catch (e: Exception) {
                r.cancel()
                throw e
            } finally {
                reply = null
                r.close()
            }
        }

        /** hls.js policy: retry everything except HTTP 4xx; separate budgets for timeouts and errors; exponential backoff. */
        fun <T> retrying(type: ErrorType, st: State, what: String, block: () -> T): T {
            var errors = 0
            var timeouts = 0
            while (true) {
                active()
                setState(st)
                try {
                    return block()
                } catch (e: Cancelled) {
                    throw e
                } catch (e: PlayException) {
                    throw e
                } catch (e: Exception) {
                    active()
                    val code = (e as? HttpException)?.code
                    val timeout = e is SocketTimeoutException
                    val tries = if (timeout) timeouts++ else errors++
                    val maxTries = if (timeout) config.timeoutRetries else config.errorRetries
                    val err = PlayError(type, false, "$what failed: ${e.message}", code, e)
                    if ((code != null && code in 400..499) || tries >= maxTries) throw PlayException(err.copy(fatal = true))
                    val delay = if (timeout) 0L else min(config.retryDelayMs shl min(tries, 20), config.maxRetryDelayMs)
                    listener.onError(err)
                    setState(State.WAITING_RETRY)
                    sleep(delay)
                }
            }
        }
    }

    // ───────────────────────────── parsing ─────────────────────────────

    private companion object {
        const val EPS = 0.05
        const val ABR_UP_FACTOR = 0.7 // hls.js abrBandWidthUpFactor
        const val ABR_DOWN_FACTOR = 0.95 // hls.js abrBandWidthFactor

        val MEDIA_TAG = Regex("^#EXT(?:INF|-X-TARGETDURATION):", RegexOption.MULTILINE)
        val ATTR = Regex("""(.+?)=(".*?"|.*?)(?:,|$)""")

        fun parseError(msg: String) = PlayException(PlayError(ErrorType.PARSE, true, msg))

        fun resolve(base: String, rel: String): String =
            try {
                URL(URL(base), rel).toString()
            } catch (e: Exception) {
                rel
            }

        fun attrs(s: String): Map<String, String> {
            val out = HashMap<String, String>()
            for (m in ATTR.findAll(s)) {
                var v = m.groupValues[2]
                if (v.length >= 2 && v.startsWith('"') && v.endsWith('"')) v = v.substring(1, v.length - 1)
                out[m.groupValues[1].trim()] = v
            }
            return out
        }

        /** "len@offset" — offset defaults to the end of the previous range. Returns [start, endExclusive). */
        fun byteRange(v: String, prevEnd: Long): Pair<Long, Long>? {
            val p = v.trim().trim('"').split('@')
            val n = p[0].toLongOrNull() ?: return null
            val s = p.getOrNull(1)?.toLongOrNull() ?: prevEnd
            return s to s + n
        }

        /** Key URI to request, null for METHOD=NONE; non-identity key systems are ignored as in hls.js. */
        fun parseKey(value: String, base: String, prev: String?): String? {
            val a = attrs(value)
            if ((a["METHOD"] ?: "") == "NONE") return null
            if ((a["KEYFORMAT"] ?: "identity") != "identity") return prev
            return a["URI"]?.let { resolve(base, it) }
        }

        fun parseMaster(text: String, base: String): List<Level> {
            val lines = text.trimStart('\uFEFF').lines().map { it.trim() }
            if (lines.firstOrNull() != "#EXTM3U") throw parseError("no EXTM3U delimiter")
            val raw = ArrayList<Level>()
            var i = 0
            while (i < lines.size) {
                val l = lines[i++]
                if (!l.startsWith("#EXT-X-STREAM-INF:")) continue
                val a = attrs(l.substringAfter(':'))
                var uri = ""
                while (i < lines.size) {
                    val n = lines[i++]
                    if (n.isNotEmpty() && !n.startsWith("#")) {
                        uri = n
                        break
                    }
                }
                if (uri.isEmpty()) continue
                val res = a["RESOLUTION"]?.split('x')
                raw += Level(
                    0,
                    resolve(base, uri),
                    (a["BANDWIDTH"] ?: a["AVERAGE-BANDWIDTH"])?.toIntOrNull() ?: 0,
                    res?.getOrNull(0)?.toIntOrNull() ?: 0,
                    res?.getOrNull(1)?.toIntOrNull() ?: 0,
                    a["CODECS"],
                    a["FRAME-RATE"]?.toDoubleOrNull() ?: 0.0
                )
            }
            if (raw.isEmpty()) throw parseError("no levels found in manifest")
            val withVideo = raw.filter { it.height > 0 } // drop audio-only variants when video ones exist
            return (withVideo.ifEmpty { raw }).sortedBy { it.bitrate }
                .mapIndexed { idx, l -> Level(idx, l.url, l.bitrate, l.width, l.height, l.codecs, l.frameRate) }
        }

        fun parseMedia(text: String, base: String): Media {
            val lines = text.trimStart('\uFEFF').lines()
            if (lines.firstOrNull()?.trim() != "#EXTM3U") throw parseError("Missing format identifier #EXTM3U")
            var targetDuration = 0
            var ended = false
            var vodType = false
            var cc = 0
            var keyUri: String? = null
            var init: Init? = null
            var duration = -1.0
            var range: Pair<Long, Long>? = null
            var prevEnd = 0L
            var sn = 0
            var startSn = 0
            var t = 0.0
            val frags = ArrayList<Fragment>()

            for (raw in lines) {
                val l = raw.trim()
                if (l.isEmpty()) continue
                if (!l.startsWith("#")) {
                    if (duration < 0) continue
                    val r = range
                    frags += Fragment(sn, cc, resolve(base, l), duration, t, r?.first ?: -1, r?.second ?: -1, keyUri, init)
                    if (r != null) prevEnd = r.second
                    t += duration
                    sn++
                    duration = -1.0
                    range = null
                    continue
                }
                val value = l.substringAfter(':', "")
                when (l.substringBefore(':')) {
                    "#EXTINF" -> duration = value.substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    "#EXT-X-BYTERANGE" -> range = byteRange(value, prevEnd)
                    "#EXT-X-TARGETDURATION" -> targetDuration = max(1, value.trim().toIntOrNull() ?: 0)
                    "#EXT-X-MEDIA-SEQUENCE" -> {
                        startSn = value.trim().toIntOrNull() ?: 0
                        sn = startSn
                    }
                    "#EXT-X-DISCONTINUITY-SEQUENCE" -> cc = value.trim().toIntOrNull() ?: 0
                    "#EXT-X-DISCONTINUITY" -> cc++
                    "#EXT-X-PLAYLIST-TYPE" -> vodType = value.trim().equals("VOD", ignoreCase = true)
                    "#EXT-X-ENDLIST" -> ended = true
                    "#EXT-X-KEY" -> keyUri = parseKey(value, base, keyUri)
                    "#EXT-X-MAP" -> {
                        val a = attrs(value)
                        val br = a["BYTERANGE"]?.let { byteRange(it, 0) }
                        init = Init(resolve(base, a["URI"] ?: ""), br?.first ?: -1, br?.second ?: -1)
                    }
                }
            }
            if (targetDuration == 0) throw parseError("Missing Target Duration")
            return Media(startSn, targetDuration, !ended && !vodType, frags)
        }
    }
}
