package app.sigmatube.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.security.MessageDigest

/** A sponsored part of a video, in milliseconds. */
data class SponsorSegment(val startMs: Long, val endMs: Long)

/**
 * Sponsored segments from SponsorBlock (sponsor.ajay.app), a community database of who-reads-
 * an-ad timestamps. Asked by hash prefix: the server never learns which video is being watched.
 */
class SponsorBlock(private val http: OkHttpClient) {

    private val cache = HashMap<String, List<SponsorSegment>>()

    suspend fun segments(videoId: String): List<SponsorSegment> = withContext(Dispatchers.IO) {
        cache[videoId]?.let { return@withContext it }
        val prefix = sha256(videoId).take(4)
        val request = Request.Builder()
            .url("$API/api/skipSegments/$prefix?categories=%5B%22sponsor%22%5D&actionTypes=%5B%22skip%22%5D")
            .build()
        val result = http.newCall(request).execute().use { response ->
            // 404 = no segment for any video with this prefix.
            if (response.code == 404) return@use emptyList()
            if (!response.isSuccessful) error("SponsorBlock: HTTP ${response.code}")
            val videos = JSONArray(response.body?.string().orEmpty())
            val video = (0 until videos.length()).map(videos::getJSONObject)
                .firstOrNull { it.optString("videoID") == videoId } ?: return@use emptyList()
            val segments = video.optJSONArray("segments") ?: JSONArray()
            (0 until segments.length()).mapNotNull { i ->
                val s = segments.getJSONObject(i).optJSONArray("segment") ?: return@mapNotNull null
                SponsorSegment((s.optDouble(0) * 1000).toLong(), (s.optDouble(1) * 1000).toLong())
                    .takeIf { it.endMs - it.startMs >= MIN_LENGTH_MS }
            }.sortedBy { it.startMs }
        }
        cache[videoId] = result
        result
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val API = "https://sponsor.ajay.app"
        const val MIN_LENGTH_MS = 1_000L
    }
}
