package me.hanime.atv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlParserVideoSourcesTest {
    private fun sources(html: String) = HtmlParser.parseVideo(html, "123").sources

    @Test
    fun readsLazySourcesAndKeepsSignedQuery() {
        val result = sources(
            """
            <video id="player" data-src="/video-480p.mp4">
                <source src="blob:placeholder" data-src="/lazy-720p.mp4">
                <source src="/current-1080p.mp4" data-src="/old-1080p.mp4">
                <source src="" data-src="//cdn.example/large.mp4?secure=a%2Fb+c&amp;expires=123" size="2160">
            </video>
            """
        )
        assertEquals(listOf("2160P", "1080P", "720P", "480P"), result.map { it.label })
        assertEquals(
            listOf(
                "https://cdn.example/large.mp4?secure=a%2Fb+c&expires=123",
                "https://hanime1.me/current-1080p.mp4",
                "https://hanime1.me/lazy-720p.mp4",
                "https://hanime1.me/video-480p.mp4",
            ),
            result.map { it.url },
        )
    }

    @Test
    fun prefersMainPlayerAndFirstSourcePerQuality() {
        val result = sources(
            """
            <video src="/ad-2160p.mp4"></video>
            <video id="player" src="/duplicate-720p.mp4">
                <source src="/main-720P.MP4?secure=abc" size="480">
                <source src="/backup-720p.mp4">
                <source src="/list.m3u8" data-src="clip.mp4" label="1080p">
            </video>
            """
        )
        assertEquals(listOf("1080P", "720P"), result.map { it.label })
        assertEquals("https://hanime1.me/clip.mp4", result[0].url)
        assertEquals("https://hanime1.me/main-720P.MP4?secure=abc", result[1].url)
    }

    @Test
    fun acceptsUnnamedVideoOrStandaloneSource() {
        assertEquals("720P", sources("""<video src="/clip.mp4" size="720"></video>""").single().label)
        assertEquals("480P", sources("""<source data-src="/clip-480p.mp4">""").single().label)
    }

    @Test
    fun ignoresInvalidSourcesAndFallsBackToLegacyScript() {
        val invalid = """
            <video id="player">
                <source src="file:///clip-720p.mp4">
                <source src="/list.m3u8?name=clip-720p.mp4" size="720">
                <source src="blob:placeholder">
            </video>
        """
        assertTrue(sources(invalid).isEmpty())
        val result = sources(invalid + "<script>const source = 'https://cdn.example/legacy.mp4'</script>")
        assertEquals("https://cdn.example/legacy.mp4", result.single().url)
    }
}
