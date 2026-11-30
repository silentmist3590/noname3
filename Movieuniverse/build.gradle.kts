// use an integer for version numbers
version = 17

cloudstream {
    description = "Movieuniverse - movieuniverse.skin (v17: TV Android 7 1GB RAM, DoH DNS, Semaphore(3), đa chất lượng HLS, 2 VI + 1 EN OpenSubs & SubDL)"
    authors = listOf("silentmist3590")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    requiresResources = false
    language = "en"
}

android {
    namespace = "com.movieuniverse"
}
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
