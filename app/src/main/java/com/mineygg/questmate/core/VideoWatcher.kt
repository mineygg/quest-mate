package com.mineygg.questmate.core

import java.io.InputStream
import java.util.concurrent.TimeUnit
import okhttp3.Request

/**
 * While a video quest is being "watched", fetches the quest's HLS stream the way the desktop client's hls.js
 * player does and throws the data away. See [PlayVideo]. Modeled on a Chromium net-log of the real client
 * (Discord 1.0.9270, Chrome 152 / Electron 44) playing a video quest:
 *  - master playlist -> lowest level's playlist + first segment (hls.js testBandwidth) -> chosen level's
 *    playlist -> its segments from index 0, plain GETs with no Range, .ts segments;
 *  - hls.js is the player here: requests are XHR-style (Sec-Fetch-Dest "empty", cors). The "video" destination
 *    only shows up on the looping mp4 previews of the quest list, which are a different thing.
 *
 * Never affects the quest: a failure here is only logged.
 */
object VideoWatcher {
    class Handle internal constructor(private val player: PlayVideo) {
        fun stop() = player.stop()
    }

    /** Returns null when the quest has no HLS asset (nothing is fetched then). */
    fun start(quest: Quest, info: TaskInfo): Handle? {
        val url = quest.videoUrl(info.key)
        if (url == null) {
            RunBus.debug("[${quest.name}] no HLS asset in the quest, the video is not fetched")
            return null
        }
        val startedAt = System.currentTimeMillis()
        val from = info.current
        val player = PlayVideo(
            PlayVideo.Config(
                headers = cdnHeaders(),
                transport = OkTransport,
                startPosition = from,
                testBandwidth = true, // seen in the capture: 144p segment 0 first, then re-fetched at the chosen level
                maxFrameRate = 30.0, // the capture's player dropped the 60 fps level (hls.js filters frameRate > 30)
                fragGapMs = 400L..2700L, // idle gaps between segment loads measured in the capture (0.4-2.7 s)
                // Playback runs in real time from where the quest left off, up to the quest's target.
                playhead = { minOf(info.target, from + (System.currentTimeMillis() - startedAt) / 1000.0) }
            ),
            Log(quest.name)
        )
        RunBus.debug("[${quest.name}] fetching video $url")
        player.start(url)
        return Handle(player)
    }

    /**
     * Request headers exactly as the capture shows them for playlists and segments (same set, same order):
     * a cross-site CORS XHR from discord.com to the CDN, sent over HTTP/3 by the real client.
     * Range is only added by [PlayVideo] for byte-range segments (none in the captured stream).
     */
    private fun cdnHeaders(): Map<String, String> = linkedMapOf(
        "sec-ch-ua-platform" to "\"${DeviceProfile.CH_PLATFORM}\"",
        "User-Agent" to DiscordConfig.agent,
        "sec-ch-ua" to DiscordConfig.secChUa,
        "sec-ch-ua-mobile" to "?0",
        "Accept" to "*/*",
        "Origin" to DiscordConfig.ORIGIN,
        "Sec-Fetch-Site" to "cross-site",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty",
        "Referer" to DiscordConfig.ORIGIN + "/",
        "Accept-Encoding" to ClientConfig.current.static.acceptEncoding,
        "Accept-Language" to DiscordLocale.acceptLanguage,
        "Priority" to "u=1, i"
    )

    /** Goes through the app's own client: same TLS stack, Chromium's Accept-Encoding with br/zstd decoding, request log. */
    private object OkTransport : PlayVideo.Transport {
        override fun open(url: String, headers: Map<String, String>, timeoutMs: Int): PlayVideo.Reply {
            val client = Http.api.newBuilder().readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS).build()
            val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
            val call = client.newCall(req)
            val res = call.execute()
            return object : PlayVideo.Reply {
                override val code = res.code
                override val body: InputStream get() = res.body!!.byteStream()
                override fun cancel() = call.cancel()
                override fun close() = res.close()
            }
        }
    }

    private class Log(private val name: String) : PlayVideo.Listener {
        override fun onManifest(levels: List<PlayVideo.Level>) =
            RunBus.debug("[$name] video: ${levels.size} quality level(s)")

        override fun onLevelSwitched(level: PlayVideo.Level) =
            RunBus.debug("[$name] video: quality ${if (level.height > 0) "${level.height}p" else "#${level.index}"}")

        override fun onSegment(segment: PlayVideo.SegmentInfo) =
            RunBus.debug("[$name] video: segment ${segment.sn} (${segment.bytes / 1024} KB)")

        override fun onEnded() = RunBus.debug("[$name] video: all segments fetched")

        override fun onError(error: PlayVideo.PlayError) {
            if (error.fatal) {
                RunBus.log("[$name] Video fetch stopped: ${error.message.take(120)}")
            } else {
                RunBus.debug("[$name] video: ${error.message.take(120)} (retrying)")
            }
        }
    }
}
