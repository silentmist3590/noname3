plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    version = 8
    description = "VidSrc.fyi (v2) - Bắt link vidsrc.fyi/vidsrc.sh về CloudStream (HTTP + Turnstile WebView tối ưu TV Android 7 RAM 1GB), DoH DNS + phụ đề 2 VI/1 EN OpenSubs & SubDL"
    authors = listOf("TJ-Plugins")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://vidsrc.fyi/favicon.ico"
}
android { namespace = "com.lagradost" }
