package app.vibessync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bestandsnamen zoals ze echt in de muziekmap staan (van YouTube, spotDL en met de hand). */
class MatchTest {
    private fun yes(title: String, artist: String, file: String, durMs: Long = 0, fileMs: Long = 0, tagArtist: String? = null) =
        assertTrue("$artist - $title  ~  $file", Match.matches(Match.Wanted(title, artist, durMs), LocalFile(file, null, tagArtist, fileMs)))

    private fun no(title: String, artist: String, file: String, durMs: Long = 0, fileMs: Long = 0, tagArtist: String? = null) =
        assertFalse("$artist - $title  !~  $file", Match.matches(Match.Wanted(title, artist, durMs), LocalFile(file, null, tagArtist, fileMs)))

    @Test fun spotdlNames() {
        yes("Mea Culpa (Ah! Ça ira!)", "Gojira, Marina Viotti, Victor Le Masne", "Gojira, Marina Viotti, Victor Le Masne - Mea Culpa (Ah! Ça ira!).mp3")
        yes("can u see me in the dark?", "Halestorm, I Prevail", "Halestorm, I Prevail - can u see me in the dark.mp3")
    }

    @Test fun youtubeStyleNames() {
        yes("Kings & Queens", "Ava Max", "Ava Max - Kings & Queens [Official Music Video].mp3")
        yes("Sweet but Psycho", "Ava Max", "Ava Max - Sweet but Psycho (Lyrics).mp3")
        yes("Mood (feat. iann dior)", "24kGoldn, iann dior", "24kGoldn - Mood (Official Audio) ft. Iann Dior.mp3")
        yes("Twilight Zone", "D-Block & S-te-Fan", "D-Block & S-te-Fan - Twilight Zone [HQ Edit].mp3")
        yes("Dreams - 2004 Remaster", "Fleetwood Mac", "Fleetwood Mac - Dreams.mp3")
        yes("Killing In the Name", "Rage Against The Machine", "Killing In The Name - Rage Against The Machine.mp3")
        yes("Shotgun", "George Ezra", "George Ezra - Shotgun.mp3")
    }

    @Test fun titleOnlyFilesNeedTagsOrSameDuration() {
        // Alleen een titel, geen artiest: dan moet de duur kloppen.
        yes("Alive", "Some Band", "Alive.mp3", durMs = 201_000, fileMs = 202_000)
        no("Alive", "Some Band", "Alive.mp3", durMs = 201_000, fileMs = 230_000)
        no("Alive", "Some Band", "Alive.mp3")
        // Met artiest in de tags is het wel duidelijk.
        yes("Alive", "Some Band", "Alive.mp3", tagArtist = "Some Band")
        no("Alive", "Some Band", "Alive.mp3", tagArtist = "Iemand Anders")
    }

    @Test fun differentSongsOrVersionsDoNotMatch() {
        no("Selfish", "Dimitri Vegas & Like Mike", "Dimitri Vegas & Like Mike ft. Era Istrefi - Selfish ( DVLM & Brennan Heart VIP Remix).mp3")
        no("Froz3n", "Sound Rush", "Sound Rush - Froz3n (Aftershock Remix) (Official Video).mp3")
        no("We Made It", "LNY TNZ", "LNY TNZ x Da Tweekaz x The Kemist - We Made It (Darren Styles Remix).mp3")
        no("Lose It All", "Brennan Heart", "Brennan Heart - Illumination.mp3")
        no("Kings & Queens", "Ava Max", "Ava Max - Salt [Official Lyric Video].mp3")
        no("Torn", "Some Other Artist", "Ava Max - Torn [Official Music Video].mp3")
        // Zelfde titel, zelfde artiest, maar een heel andere duur: andere versie.
        no("Shotgun", "George Ezra", "George Ezra - Shotgun.mp3", durMs = 201_000, fileMs = 330_000)
    }

    @Test fun originalFindsOriginalNotTheRemix() {
        yes("Froz3n", "Sound Rush", "Sound Rush - Froz3n [HQ Original].mp3")
        yes("We Made It", "LNY TNZ, Da Tweekaz, The Kemist", "LNY TNZ x Da Tweekaz x The Kemist - We Made It [Official Music Video].mp3")
    }
}
