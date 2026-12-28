package app.vibessync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CacheTest {
    private val hit = YtHit("abc123", "Soft Spine", "Spiritbox", null, 184_000, "https://i.ytimg.com/x.jpg")
    private val snap = Snapshot(
        SpLink(Kind.PLAYLIST, "B".repeat(22)), "Post v3",
        listOf(LocalTrack("A".repeat(22), "Soft Spine", "Spiritbox", null), LocalTrack("C".repeat(22), "Song", "A, B", "https://i.scdn.co/x")),
        Origin.SPOTDL, "https://i.scdn.co/cover", mapOf("A".repeat(22) to hit), auto = true,
    )
    private val folders = listOf(
        LocalFolder("post_v3", "primary:Music/post_v3", snap, listOf(
            LocalFile("Spiritbox - Soft Spine.mp3", "Soft Spine", "Spiritbox", 184_000, "primary:Music/post_v3/a.mp3"),
            LocalFile("zonder tags.mp3"),
        )),
        LocalFolder("los", "primary:Music/los", null, emptyList()),
    )

    @Test fun stateRoundTrips() {
        val live = mapOf(
            "post_v3" to Live(92, 3, false, "Post v3 (nieuw)", "https://i.scdn.co/n"),
            "los" to Live(10, 0, true, hidden = true),
        )
        val json = Cache.stateJson("content://root", folders, 4, live)
        val st = Cache.parseState(json, "content://root")!!
        assertEquals(folders, st.folders)
        assertEquals(4, st.looseInRoot)
        assertEquals(live, st.live)
        // De gekoppelde map herkent nog steeds wat erin staat.
        assertEquals(1, st.folders[0].present)
    }

    @Test fun otherRootOrBrokenFileIsIgnored() {
        val json = Cache.stateJson("content://root", folders, 0, emptyMap())
        assertNull(Cache.parseState(json, "content://andere"))
        assertNull(Cache.parseState("{kapot", "content://root"))
    }

    @Test fun spotifyListRoundTrips() {
        val p = SpPlaylist(
            "B".repeat(22), "Post v3", null,
            listOf(SpTrack("Soft Spine", "Spiritbox", 184_000, "spotify:track:" + "A".repeat(22))),
            Kind.ALBUM, "Spiritbox",
        )
        assertEquals(p, Cache.parseList(Cache.listJson(p))!!.second)
    }
}
