<div align="center">

# Vibes Sync

**Je Spotify-playlists als mp3's op je telefoon, en vanzelf bijgehouden.**
Plak een link en Vibes Sync zet de nummers als mp3 in een map. Komt er iets bij in Spotify, dan komt het er 's nachts vanzelf bij.

[**Download de nieuwste versie**](https://github.com/yourivdloo/vibes-sync/releases/latest/download/Vibes-Sync.apk) · [Alle versies](https://github.com/yourivdloo/vibes-sync/releases)

</div>

---

## Waarom Vibes Sync

Je playlists in Spotify blijven je playlists, maar de muziek staat gewoon als bestand op je telefoon: te gebruiken zonder internet, in elke speler, en voor altijd. Vibes Sync kijkt eerst wat er al staat, downloadt alleen wat ontbreekt en overschrijft nooit zomaar iets.

## Functies

### Downloaden
- **Plak een link** van een playlist, album of nummer, of deel hem vanuit de Spotify-app.
- **Alleen wat ontbreekt:** je ziet eerst wat er nieuw is; wat er al staat wordt overgeslagen.
- **De goede versie:** Vibes Sync kiest zelf de best passende versie. Klopt die niet, luister even en kies een andere.

### Bijhouden
- **Elke nacht bijgewerkt:** nieuwe nummers in je playlist komen er vanzelf bij.
- **Niets kwijt:** haal je een nummer uit je Spotify-playlist, dan kun je het in de app nog 30 dagen terugzetten.

### Songteksten
Nieuwe nummers krijgen meteen een songtekst, en nummers die je al had krijgen er alsnog een.

### Altijd bij
De app werkt zichzelf bij met één tik.

## Installeren

1. Open op je telefoon de link [**Vibes-Sync.apk**](https://github.com/yourivdloo/vibes-sync/releases/latest/download/Vibes-Sync.apk) (ongeveer 60 MB).
2. Open het gedownloade bestand en tik op **Installeren**. Vraagt Android of je browser apps mag installeren, zet dat dan aan.
3. Kies in de app een hoofdmap voor je muziek, bijvoorbeeld *Music*.

Daarna hoef je niets meer te doen: nieuwe versies meldt de app zelf.

**Nodig:** Android 10 of nieuwer. Je hebt geen Spotify-account nodig; de playlist moet wel openbaar zijn.

## Privacy

Vibes Sync heeft geen account en verzamelt niets. Je logt nergens in: de app leest alleen openbare playlists en gebruikt nooit je eigen Spotify-account. Verder zoekt de app de muziek op YouTube Music, haalt hij songteksten bij LRCLIB en kijkt hij bij GitHub of er een update is.

## Hoort bij

[**Vibes MP3**](https://github.com/yourivdloo/vibes-mp3) is de lightweight muziekspeler voor dezelfde mappen, met meelopende songteksten en samen luisteren.

## Gemaakt met

Kotlin en Jetpack Compose. Downloaden gaat met yt-dlp en ffmpeg (via youtubedl-android), songteksten komen van [LRCLIB](https://lrclib.net).

## Zelf bouwen

De broncode staat in deze repository. Bouwen kan met Android Studio, of vanaf de command line met JDK 17 (of nieuwer) en de Android SDK:

```sh
./gradlew assembleRelease
```

De APK staat daarna in `app/build/outputs/apk/release/`.

---

<sub>Een persoonlijk project, niet in de Play Store. Bedoeld voor persoonlijk gebruik; respecteer de rechten van artiesten.</sub>
