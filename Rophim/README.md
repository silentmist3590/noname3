# Rophim CloudStream 4.5.2 Plugin (com.lagradost)

Plugin lấy nguồn **chính thức và duy nhất** từ [rophimz.to](https://rophimz.to/trang-chu) (`api.clubc.org`) cho CloudStream **4.5.2**.

## 1. Tính năng chính
- **Chỉ lấy server từ Rophim**: Hỗ trợ đầy đủ các server của Rophim như `Phụ đề`, `Thuyết Minh`, `Lồng Tiếng` (giải mã `hexXorDecrypt` trực tiếp hoặc WebView fallback nếu là embed). Không sử dụng server backup ngoài Rophim.
- **Tách nhiều chất lượng video HLS**: Tự động parse `#EXT-X-STREAM-INF` từ master `.m3u8` để hiện đủ `Auto`, `4K 2160p`, `1080p`, `720p`, `480p`, `360p`.
- **Tự động nạp 02 phụ đề Việt + 01 phụ đề Anh**: Tận dụng sẵn `tmdb_id` / `imdb_id` / `origin_name` của Rophim để tìm và nạp từ **OpenSubtitles** (REST + V3) và **SubDL** (kèm `SubdlLoopbackProxy` tự giải nén `.zip`), cùng phụ đề gốc Rophim (nếu có).
- **Chống chặn IP & Bypass Cloudflare 403**:
  - Tích hợp `RophimWebSession` + `RophimJsBridge` tự vượt Cloudflare HTTP 403 bằng WebView session nền.
  - Mục Cài đặt plugin cho phép cấu hình `Relay / Worker URL`, `HTTP / SOCKS5 Proxy`, và `SubDL API Key` (hữu ích khi gặp giới hạn vùng `232011` / IP ngoài Việt Nam).
- **ClipboardLogger**: Tự động sao chép log quá trình fetch, giải mã, server & phụ đề vào Clipboard Android để kiểm tra lỗi nhanh.

## 2. Cách build `.cs3`
1. Đảm bảo thư mục `Rophim/` nằm trong repo Gradle plugin CloudStream 4.5.2 (có `settings.gradle.kts` gồm `include(":Rophim")`).
2. Chạy `./gradlew :Rophim:make` để xuất file `Rophim.cs3` trong `Rophim/build/`.
