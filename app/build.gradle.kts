import java.text.SimpleDateFormat
import java.util.Date

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.vibessync"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "app.vibessync"
        minSdk = 29
        targetSdk = 36
        // Gaat vanzelf omhoog bij elke build (minuten sinds 1-1-2026), zodat Android een update ziet.
        versionCode = ((System.currentTimeMillis() - 1_767_225_600_000L) / 60_000L).toInt()
        versionName = SimpleDateFormat("yyyy.MM.dd-HHmm").format(Date())
        // Alleen 64-bit ARM: dat zijn vrijwel alle telefoons van de laatste jaren, en het scheelt veel ruimte.
        ndk { abiFilters += "arm64-v8a" }
    }

    // Vaste sleutel voor alle versies: zonder dezelfde sleutel kan een update niet over de oude heen.
    // Dit is de sleutel waarmee de eerste versies al ondertekend waren. Bewaar hem goed (zie vibes-sleutel/LEESMIJ.txt).
    // Staat de sleutel niet op deze plek (zelf bouwen vanaf GitHub), dan de gewone testsleutel.
    val vibesKey = file("../../vibes-sleutel/vibes.keystore")
    signingConfigs {
        create("vibes") {
            storeFile = if (vibesKey.exists()) vibesKey else file(System.getProperty("user.home") + "/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            // Alleen ongebruikte code weghalen; de downloadbibliotheken blijven helemaal staan
            // (zie proguard-rules.pro). Scheelt zo'n 25 MB.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("vibes")
        }
    }

    // yt-dlp, python en quickjs zitten als .so in de app en worden als programma gestart,
    // dus ze moeten uitgepakt op de telefoon staan.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.activity:activity-compose:1.13.0")

    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    // Alleen voor voorbeluisteren (kort fragment van YouTube of uit de map).
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
