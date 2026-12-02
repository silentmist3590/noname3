plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "en"
    description = "Pinku Eiga (pinkueiga.net) + phu de OpenSubtitles / SubDL"
    authors = listOf("silentmist3590")
    version = 1
    status = 1
    tvTypes = listOf("Movie", "NSFW", "TvSeries")
}

android {
    namespace = "com.lagradost.eiga"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
    }
}

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:-SNAPSHOT")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
