version = 2

cloudstream {
    description = "EroticMV (eroticmv.com) — trích xuất trực tiếp VidoRev Base64 HLS/MP4, WebView vượt Cloudflare 403, Proxy/Relay, ClipboardLogger và tự động nạp 02 VI + 01 EN từ OpenSubtitles & SubDL. Nội dung 18+."
    authors = listOf("silentmist3590")

    /**
     * Status int:
     * 0: Down | 1: Ok | 2: Slow | 3: Beta only
     */
    status = 1

    tvTypes = listOf("Movie", "NSFW")
    requiresResources = false
    language = "vi"
    iconUrl = "https://www.google.com/s2/favicons?domain=eroticmv.com&sz=%size%"
}

android {
    namespace = "com.lagradost"
}
