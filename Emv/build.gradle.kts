// Tăng số này mỗi lần cập nhật để CloudStream nhận bản mới
version = 1

cloudstream {
    description = "EroticMV (eroticmv.com) — nhiều server/chất lượng, phụ đề từ trang + tự tải OpenSubtitles/SubDL (ưu tiên tiếng Việt). Nội dung 18+."
    authors = listOf("silentmist3590")

    /**
     * Status int:
     * 0: Down | 1: Ok | 2: Slow | 3: Beta only
     */
    status = 1

    tvTypes = listOf("Movies","NSFW")
    language = "vi"
    iconUrl = "https://www.google.com/s2/favicons?domain=eroticmv.com&sz=%size%"
}
android {
    namespace = "com.lagradost"
}
