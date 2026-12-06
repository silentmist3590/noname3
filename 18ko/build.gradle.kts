cloudstream {
    description = "18ko (18korean.net) provider with OpenSubtitles / SubDL and AutoSub AI subtitles"
    authors = listOf("silentmist3590")
    status = 1
    version = 1
    tvTypes = listOf("Movie", "TvSeries")
    requiresResources = false
    language = "en"
    iconUrl = "https://18korean.net/uploads/18kr-favicon-935dd8445229.png"
}

android {
    namespace = "com.lagradost"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
