package com.nuvio.tv.data.trailer

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YouTube answers a player request without a visitor id with the bot check, for nearly every
 * video. When the watch page is refused, the id has to come from the player's own reply.
 */
class InAppYouTubeExtractorVisitorIdTest {

    private val playerVisitorIds = mutableListOf<String?>()
    private var watchPageRequests = 0

    @Test
    fun `a refused watch page still gives a trailer`() = runTest {
        val extractor = extractor(watchStatus = 429)

        assertEquals("https://video.test/v", extractor.extractPlaybackSource(VIDEO_ID)?.videoUrl)
        assertEquals(listOf(null, VISITOR_ID), playerVisitorIds)
        assertFalse(extractor.isRateLimited())
    }

    @Test
    fun `a watch page without a visitor id still gives a trailer`() = runTest {
        val extractor = extractor(watchStatus = 200, watchBody = "<html>consent</html>")

        assertEquals("https://video.test/v", extractor.extractPlaybackSource(VIDEO_ID)?.videoUrl)
    }

    @Test
    fun `the visitor id from a reply is used for the next trailer`() = runTest {
        val extractor = extractor(watchStatus = 429)
        extractor.extractPlaybackSource(VIDEO_ID)
        playerVisitorIds.clear()

        extractor.extractPlaybackSource(OTHER_VIDEO_ID)

        assertEquals(listOf<String?>(VISITOR_ID), playerVisitorIds)
        assertEquals(1, watchPageRequests)
    }

    @Test
    fun `a bot check that persists with a visitor id pauses extraction`() = runTest {
        val extractor = extractor(watchStatus = 429, acceptVisitorId = false)

        assertNull(extractor.extractPlaybackSource(VIDEO_ID))
        assertTrue(extractor.isRateLimited())
        // One extra request for the missing id, then one per client.
        assertEquals(4, playerVisitorIds.size)
    }

    @Test
    fun `reads the visitor id from a player reply`() {
        assertEquals("abc", visitorDataFromReply(mapOf("responseContext" to mapOf("visitorData" to "abc"))))
        assertNull(visitorDataFromReply(mapOf("responseContext" to mapOf("visitorData" to ""))))
        assertNull(visitorDataFromReply(emptyMap<String, Any>()))
    }

    private fun extractor(
        watchStatus: Int,
        watchBody: String = "",
        acceptVisitorId: Boolean = true
    ) = InAppYouTubeExtractor(
        testInterceptor = Interceptor { chain ->
            val request = chain.request()
            val (status, body) = if (request.url.encodedPath == "/watch") {
                watchPageRequests++
                watchStatus to watchBody
            } else {
                val visitorId = request.header("x-goog-visitor-id")
                playerVisitorIds += visitorId
                200 to if (visitorId == VISITOR_ID && acceptVisitorId) PLAYABLE else BOT_CHECK
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    ) { _, _, _, _ -> true }

    private companion object {
        const val VIDEO_ID = "U2Qp5pL3ovA"
        const val OTHER_VIDEO_ID = "qiuSBWVdgLI"
        const val VISITOR_ID = "visitor-1"
        const val BOT_CHECK = """{"responseContext":{"visitorData":"$VISITOR_ID"},
            "playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you’re not a bot"}}"""
        const val PLAYABLE = """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
            {"url":"https://video.test/v","mimeType":"video/mp4; codecs=\"avc1.640028\"","height":1080},
            {"url":"https://video.test/a","mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":128000}]}}"""
    }
}
