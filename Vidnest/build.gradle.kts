plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "VidNest (vidnext.pro) - Nova/Comet/Raven/Zenith HLS & DASH + VidNestLocalProxy + Phụ đề 2 VI + 1 EN (OpenSubs & SubDL)"
    authors = listOf("TJ-Plugins")
    status = 1
    version = 3
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://vidnext.pro/favicon.svg"
}
android { namespace = "com.lagradost" }
