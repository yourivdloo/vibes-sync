package app.vibessync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class StoreTest {
    private fun sp(title: String, artist: String, id: String) =
        SpTrack(title, artist, 200_000, "spotify:track:$id")

    private fun id(n: Int) = "A".repeat(21) + ('a' + n)

    private fun spotdl(listId: String, name: String, songs: List<Pair<String, List<String>>>) = JSONObject()
        .put("type", "sync")
        .put("query", JSONArray().put("https://open.spotify.com/playlist/$listId"))
        .put("songs", JSONArray(songs.mapIndexed { i, (title, artists) ->
            JSONObject().put("name", title).put("artists", JSONArray(artists)).put("artist", artists[0])
                .put("url", "https://open.spotify.com/track/${id(i)}").put("list_name", name)
                .put("cover_url", "https://i.scdn.co/image/x")
        }))
        .toString()

    private val listId = "B".repeat(22)

    @Test fun readsSpotdlSyncFile() {
        val s = Store.parseSpotdl(spotdl(listId, "Post v3", listOf("Soft Spine" to listOf("Spiritbox"), "Song" to listOf("A", "B"))))!!
        assertEquals(SpLink(Kind.PLAYLIST, listId), s.link)
        assertEquals("Post v3", s.name)
        assertEquals(Origin.SPOTDL, s.origin)
        assertEquals("A, B", s.tracks[1].artist)
        assertEquals(id(0), s.tracks[0].id)
        assertEquals("https://i.scdn.co/image/x", s.cover)
    }

    @Test fun sidecarRoundTrip() {
        val p = SpPlaylist(listId, "Mijn lijst", "https://c", listOf(sp("T", "A", id(1))), Kind.PLAYLIST)
        val s = Store.parseSidecar(Store.sidecarJson(p))!!
        assertEquals(SpLink(Kind.PLAYLIST, listId), s.link)
        assertEquals("Mijn lijst", s.name)
        assertEquals(Origin.VIBES, s.origin)
        assertEquals(listOf(LocalTrack(id(1), "T", "A")), s.tracks)
    }

    @Test fun chosenVersionsAreRemembered() {
        val p = SpPlaylist(listId, "Lijst", null, listOf(sp("T", "A", id(1)), sp("U", "B", id(2))), Kind.PLAYLIST)
        val live = YtHit("abcdefghijk", "T (Studio)", "A", "Album", 200_000, "https://thumb")
        val first = Store.parseSidecar(Store.sidecarJson(p, null, mapOf(id(1) to live)))!!
        assertEquals(live, first.picks[id(1)])
        // Een volgende sync (zonder nieuwe keuze) houdt de oude keuze vast, en een nieuwe komt erbij.
        val other = YtHit("zyxwvutsrqp", "U", "B", null, 180_000, null)
        val second = Store.parseSidecar(Store.sidecarJson(p, first, mapOf(id(2) to other)))!!
        assertEquals(setOf(id(1), id(2)), second.picks.keys)
        assertEquals(live, second.picks[id(1)])
        val third = Store.parseSidecar(Store.sidecarJson(p, second))!!
        assertEquals(second.picks, third.picks)
    }

    @Test fun nightlyMarkIsKeptUntilChanged() {
        val p = SpPlaylist(listId, "Lijst", null, listOf(sp("T", "A", id(1))), Kind.PLAYLIST)
        val off = Store.parseSidecar(Store.sidecarJson(p))!!
        assertFalse(off.auto)
        val on = Store.parseSidecar(Store.sidecarJson(p, off, auto = true))!!
        assertTrue(on.auto)
        // Een gewone sync (downloaden, koppelen, 's nachts) laat het aan.
        assertTrue(Store.parseSidecar(Store.sidecarJson(p, on))!!.auto)
        // Een andere playlist erft het niet.
        val other = SpPlaylist("D".repeat(22), "Ander", null, p.tracks)
        assertFalse(Store.parseSidecar(Store.sidecarJson(other, on))!!.auto)
        assertFalse(Store.parseSidecar(Store.sidecarJson(p, on, auto = false))!!.auto)
    }

    private fun linkedFolder(tracks: List<Pair<String, Int>>, files: List<String>): LocalFolder {
        val snap = Snapshot(SpLink(Kind.PLAYLIST, listId), "Lijst", tracks.map { (t, n) -> LocalTrack(id(n), t, "Band") }, Origin.VIBES)
        return LocalFolder("lijst", "doc:lijst", snap, files.map { LocalFile(it, docId = "doc:$it") })
    }

    @Test fun onlyTracksRemovedFromSpotifyMayGo() {
        val f = linkedFolder(listOf("A" to 0, "B" to 1, "C" to 2), listOf("Band - A.mp3", "Band - B.mp3", "Band - C.mp3", "Eigen - Ding.mp3"))
        val now = SpPlaylist(listId, "Lijst", null, listOf(sp("A", "Band", id(0)), sp("B", "Band", id(1))))
        val gone = Store.removable(now, Store.diff(now, listOf(f)))
        assertEquals(listOf("Band - C.mp3"), gone.map { it.second.name })
    }

    @Test fun sameSongWithNewSpotifyIdIsKept() {
        // Spotify gaf "B" een nieuw id: oud id is weg uit de lijst, maar het bestand hoort nog bij een nummer dat er wél in staat.
        val f = linkedFolder(listOf("A" to 0, "B" to 1), listOf("Band - A.mp3", "Band - B.mp3"))
        val now = SpPlaylist(listId, "Lijst", null, listOf(sp("A", "Band", id(0)), sp("B", "Band", id(9))))
        assertTrue(Store.removable(now, Store.diff(now, listOf(f))).isEmpty())
    }

    @Test fun nothingIsRemovedWhenUnsure() {
        val f = linkedFolder(listOf("A" to 0, "B" to 1), listOf("Band - A.mp3", "Band - B.mp3"))
        // Lege lijst (storing): niets.
        val empty = SpPlaylist(listId, "Lijst", null, emptyList())
        assertTrue(Store.removable(empty, Store.diff(empty, listOf(f))).isEmpty())
        // Afgekapte lijst (100 nummers): niets.
        val capped = SpPlaylist(listId, "Lijst", null, (10 until 110).map { sp("X$it", "Ander", "C".repeat(18) + "%04d".format(it)) })
        assertTrue(Store.removable(capped, Store.diff(capped, listOf(f))).isEmpty())
        // Map die niet aan deze playlist gekoppeld is: niets.
        val other = SpPlaylist("E".repeat(22), "Lijst", null, listOf(sp("A", "Band", id(0))))
        assertTrue(Store.removable(other, Store.diff(other, listOf(f), chosen = "lijst")).isEmpty())
    }

    @Test fun onlyAFewGoAutomatically() {
        assertTrue(Store.safeToAutoRemove(1, 81))
        assertTrue(Store.safeToAutoRemove(5, 81))
        assertFalse(Store.safeToAutoRemove(6, 81))
        assertFalse(Store.safeToAutoRemove(3, 10))
        assertTrue(Store.safeToAutoRemove(2, 10))
        assertTrue(Store.safeToAutoRemove(1, 3))
        assertFalse(Store.safeToAutoRemove(0, 10))
    }

    @Test fun keysIgnoreSmallDifferences() {
        // spotDL laat het vraagteken weg in de bestandsnaam.
        assertEquals(
            Store.key("Halestorm, I Prevail", "can u see me in the dark?"),
            Store.keyOfFile("Halestorm, I Prevail - can u see me in the dark.mp3"),
        )
        assertEquals(Store.key("Måneskin", "ZITTI E BUONI"), Store.keyOfFile("Maneskin - Zitti e buoni.mp3"))
        assertTrue(Store.isAudio("x.MP3"))
        assertFalse(Store.isAudio("x.spotdl"))
    }

    private fun folder(name: String, snapshot: Snapshot?, files: List<String>) =
        LocalFolder(name, "doc:$name", snapshot, files.map { LocalFile(it) })

    @Test fun diffFindsLinkedFolderAndWhatIsMissing() {
        val snap = Store.parseSpotdl(spotdl(listId, "Post v3", listOf("One" to listOf("A"), "Two" to listOf("B"), "Gone" to listOf("C"))))!!
        val f = folder("post_v3", snap, listOf("A - One.mp3", "B - Two.mp3", "C - Gone.mp3"))
        val now = SpPlaylist(listId, "Post v3", null, listOf(sp("One", "A", id(0)), sp("Two", "B", id(1)), sp("New", "D", id(9))))
        val d = Store.diff(now, listOf(folder("2025", null, listOf("x.mp3")), f))
        assertEquals(TargetKind.LINKED, d.target.kind)
        assertEquals("post_v3", d.target.folderName)
        assertEquals(listOf("One", "Two"), d.present.map { it.title })
        assertEquals(listOf("New"), d.missing.map { it.title })
        assertEquals(listOf("Gone"), d.removed.map { it.title })
    }

    @Test fun diffRecognisesRenamedTrackById() {
        val snap = Store.parseSpotdl(spotdl(listId, "L", listOf("Old Title" to listOf("A"))))!!
        val f = folder("L", snap, listOf("A - Old Title.mp3"))
        val now = SpPlaylist(listId, "L", null, listOf(sp("New Title - Remastered", "A", id(0))))
        val d = Store.diff(now, listOf(f))
        assertEquals(1, d.present.size)
        assertTrue(d.missing.isEmpty())
    }

    @Test fun diffUsesSameNameFolderOrMakesNewOne() {
        val now = SpPlaylist(listId, "Chill", null, listOf(sp("One", "A", id(0))))
        // Map met dezelfde naam, niet gekoppeld: aanvullen.
        val plain = folder("chill", null, listOf("A - One.mp3"))
        val d1 = Store.diff(now, listOf(plain))
        assertEquals(TargetKind.SAME_NAME, d1.target.kind)
        assertEquals(1, d1.present.size)
        // Map met dezelfde naam die bij een andere playlist hoort: niet overnemen.
        val other = folder("Chill", Snapshot(SpLink(Kind.PLAYLIST, "C".repeat(22)), "Chill", emptyList(), Origin.VIBES), emptyList())
        val d2 = Store.diff(now, listOf(other))
        assertEquals(TargetKind.NEW, d2.target.kind)
        assertEquals("Chill (2)", d2.target.folderName)
        // Niets: nieuwe map.
        val d3 = Store.diff(now, emptyList())
        assertEquals(TargetKind.NEW, d3.target.kind)
        assertEquals("Chill", d3.target.folderName)
        assertEquals(1, d3.missing.size)
    }

    @Test fun nearlySameNameIsRecognised() {
        val now = SpPlaylist(listId, "relisten v3", null, listOf(sp("Brand New", "Nobody", id(0))))
        val d = Store.diff(now, listOf(folder("relisten_v3", null, emptyList())))
        assertEquals(TargetKind.SAME_NAME, d.target.kind)
        assertEquals("relisten_v3", d.target.folderName)
    }

    @Test fun folderIsFoundByContentEvenWithOtherName() {
        val tracks = (0 until 10).map { sp("Song $it", "Band", id(it)) }
        val now = SpPlaylist(listId, "Totaal Anders", null, tracks)
        val full = folder("mijn mix", null, (0 until 9).map { "Band - Song $it.mp3" })
        val little = folder("random", null, listOf("Band - Song 1.mp3", "Other - Thing.mp3"))
        val d = Store.diff(now, listOf(little, full))
        assertEquals(TargetKind.CONTENT, d.target.kind)
        assertEquals("mijn mix", d.target.folderName)
        assertEquals(9, d.present.size)
        assertEquals(listOf("Song 9"), d.missing.map { it.title })
        assertEquals(listOf("mijn mix", "random"), d.options.map { it.folder.name })
        assertEquals(listOf(9, 1), d.options.map { it.present })
        // Te weinig overlap: geen automatische keuze, wel een nieuwe map met waarschuwing in de opties.
        val d2 = Store.diff(now, listOf(little))
        assertEquals(TargetKind.NEW, d2.target.kind)
    }

    @Test fun choosingAnotherFolderShowsWhatWouldHappen() {
        val tracks = (0 until 4).map { sp("Song $it", "Band", id(it)) }
        val now = SpPlaylist(listId, "Lijst", null, tracks)
        val a = folder("a", null, listOf("Band - Song 0.mp3"))
        val b = folder("b", null, listOf("Band - Song 0.mp3", "Band - Song 1.mp3", "Band - Song 2.mp3"))
        val chosen = Store.diff(now, listOf(a, b), chosen = "a")
        assertEquals(TargetKind.CHOSEN, chosen.target.kind)
        assertEquals(1, chosen.present.size)
        assertEquals(3, chosen.missing.size)
        val fresh = Store.diff(now, listOf(a, b), chosen = Store.NEW_FOLDER)
        assertEquals(TargetKind.NEW, fresh.target.kind)
        assertEquals("Lijst", fresh.target.folderName)
        assertEquals(4, fresh.missing.size)
    }

    @Test fun folderOfAnotherPlaylistIsNeverTakenOver() {
        val tracks = (0 until 4).map { sp("Song $it", "Band", id(it)) }
        val now = SpPlaylist(listId, "Lijst", null, tracks)
        val owned = folder("andere", Snapshot(SpLink(Kind.PLAYLIST, "C".repeat(22)), "Andere lijst", emptyList(), Origin.SPOTDL),
            (0 until 4).map { "Band - Song $it.mp3" })
        val d = Store.diff(now, listOf(owned))
        assertEquals(TargetKind.NEW, d.target.kind)
        assertEquals("Andere lijst", d.options.single().ownedBy)
    }

    @Test fun duplicatesInPlaylistCountOnce() {
        val t = sp("Song", "Band", id(0))
        val now = SpPlaylist(listId, "Lijst", null, listOf(t, t, sp("Song", "Band", id(1)), sp("Other", "Band", id(2))))
        val d = Store.diff(now, emptyList())
        assertEquals(2, d.duplicates)
        assertEquals(listOf("Song", "Other"), d.missing.map { it.title })
        // Welke dubbel staan, op welke plek, en of het op Spotify andere versies zijn.
        val dupe = d.dupes.single()
        assertEquals(listOf(1, 2, 3), dupe.entries.map { it.first })
        assertTrue(dupe.differentIds)
    }

    @Test fun sameSpotifyIdTwiceIsNotADifferentVersion() {
        val a = sp("A", "Band", id(0))
        val b = sp("B", "Band", id(1))
        val d = Store.diff(SpPlaylist(listId, "Lijst", null, listOf(a, b, a)), emptyList())
        assertEquals(1, d.duplicates)
        assertEquals(listOf(1, 3), d.dupes.single().entries.map { it.first })
        assertFalse(d.dupes.single().differentIds)
    }

    @Test fun singleTracksGoToLooseFolder() {
        val now = SpPlaylist("x", "Dreams", null, listOf(sp("Dreams", "Fleetwood Mac", id(0))), Kind.TRACK)
        val d = Store.diff(now, listOf(folder("Losse nummers", null, listOf("Fleetwood Mac - Dreams.mp3"))))
        assertEquals("Losse nummers", d.target.folderName)
        assertTrue(d.missing.isEmpty())
    }

    /** Controle met een echte back-up (MUSIC_BACKUP_DIR): de spotDL-mappen moeten vrijwel compleet herkend worden. */
    @Test fun realBackupFoldersAreRecognised() {
        // Een map met echte spotDL-mappen; zonder MUSIC_BACKUP_DIR wordt deze test overgeslagen.
        val root = File(System.getenv("MUSIC_BACKUP_DIR") ?: "")
        assumeTrue(root.isDirectory)
        val dirs = root.listFiles()!!.filter { it.isDirectory }
        var linked = 0
        for (dir in dirs) {
            val files = dir.listFiles()!!.toList()
            val snap = files.firstOrNull { it.name.endsWith(".spotdl") }?.let { Store.parseSpotdl(it.readText()) } ?: continue
            linked++
            val f = LocalFolder(dir.name, dir.name, snap, files.filter { Store.isAudio(it.name) }.map { LocalFile(it.name) })
            println("${dir.name}: ${f.present} van ${f.total} herkend")
            assertNotNull(snap.link)
            assertTrue("${dir.name}: ${f.present}/${f.total}", f.present >= f.total * 0.9)
        }
        assertTrue(linked >= 1)
    }

    /**
     * Het geval van relisten_v3: stel dat de spotDL-bestanden weg zijn. Plak je dan de playlist, dan moet
     * de app aan de inhoud de goede map vinden, en mogen de andere mappen niet ineens "vol" lijken.
     */
    @Test fun realBackupFoldersAreFoundWithoutSyncFiles() {
        // Een map met echte spotDL-mappen; zonder MUSIC_BACKUP_DIR wordt deze test overgeslagen.
        val root = File(System.getenv("MUSIC_BACKUP_DIR") ?: "")
        assumeTrue(root.isDirectory)
        val dirs = root.listFiles()!!.filter { it.isDirectory }
        // Alle mappen zonder sync-bestand, alleen met hun muziek.
        val bare = dirs.map { d -> LocalFolder(d.name, d.name, null, d.listFiles()!!.filter { Store.isAudio(it.name) }.map { LocalFile(it.name) }) }
        var checked = 0
        for (dir in dirs) {
            val json = dir.listFiles()!!.firstOrNull { it.name.endsWith(".spotdl") }?.readText() ?: continue
            val songs = JSONObject(json).getJSONArray("songs")
            val tracks = (0 until songs.length()).map { songs.getJSONObject(it) }.map { s ->
                val artists = s.getJSONArray("artists")
                SpTrack(s.getString("name"), (0 until artists.length()).joinToString(", ") { artists.getString(it) },
                    s.optLong("duration") * 1000, "spotify:track:" + Store.trackId(s.getString("url")))
            }
            val name = songs.getJSONObject(0).optString("list_name")
            val d = Store.diff(SpPlaylist("X".repeat(22), name, null, tracks), bare)
            val unique = tracks.size - d.duplicates
            println("$name -> ${d.target.folderName} (${d.target.kind}): ${d.present.size} van $unique; daarna: " +
                d.options.drop(1).take(3).joinToString { "${it.folder.name} ${it.present}" })
            assertEquals(dir.name, d.target.folderName)
            assertTrue("${dir.name}: ${d.present.size}/$unique", d.present.size >= unique * 0.95)
            // De goede map scoort het hoogst. Andere mappen mogen nummers delen (playlists overlappen echt),
            // maar zonder de goede map wordt er niets automatisch gekozen.
            assertEquals(dir.name, d.options.first().folder.name)
            val without = Store.diff(SpPlaylist("X".repeat(22), name, null, tracks), bare.filter { it.name != dir.name })
            assertEquals("$name zonder eigen map", TargetKind.NEW, without.target.kind)
            checked++
        }
        assertTrue(checked >= 1)
    }
}
