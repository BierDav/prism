package at.quickme.prism.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OverdubTracksTest {
    @Test
    fun onlyUploadedTracksForThisBuild() {
        val tracks = OverdubTracks("android-updates", "overdub-42")
        val release = """{"assets":[
            {"state":"uploaded","name":"overdub-42.ovd"},
            {"state":"uploaded","name":"overdub-42.tar.gz"},
            {"state":"uploaded","name":"overdub-42-main.ovd"},
            {"state":"uploaded","name":"overdub-42-pr-63.ovd"},
            {"state":"uploaded","name":"overdub-42-beta.ovd"},
            {"state":"uploaded","name":"overdub-42-../other.ovd"},
            {"state":"uploaded","name":"overdub-43-pr-64.ovd"},
            {"state":"starter","name":"overdub-42-pr-65.ovd"}
        ]}"""
        assertEquals(listOf("beta", "pr-63"), tracks.names(release.encodeToByteArray()))
        assertEquals("https://github.com/BierDav/prism/releases/download/android-updates/overdub-42-pr-63.ovd", tracks.download("pr-63"))
        assertFailsWith<IllegalArgumentException> { tracks.download("../other") }
        assertFailsWith<IllegalArgumentException> { tracks.download("main") }
    }
}
