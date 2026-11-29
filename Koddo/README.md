# Koddo CloudStream 4.5.2 Plugin (com.lagradost)

## 1. Tính năng chính
- **Chỉ lấy 14 server chính thức từ `koddo.to` (không lấy server backup bên ngoài)**:
  - **Server 1 (Glendale)**: Player gốc của `koddo.to` (`/c/v2/.../master.m3u8`).
  - **Server 2 → 14 từ player Koddo**: `Vidnest`, `Vidsrc`, `Vidcore`, `MoviesAPI`, `Peach`, `Vidzee`, `VSEmbed`, `Vidrock (vidrock.ru)`, `Vidsync`, `Vidlux`, `VidAPI`, `Vidlink`, `Vidfast`.
  - Tự động tách master `.m3u8` thành từng mức chất lượng (`4K 2160p`, `1080p`, `720p`, `480p`, `360p`).
- **ClipboardLogger**: Tự động copy toàn bộ log (giải mã TMDB ID từ `embed_ref`, trạng thái 14 server Koddo, chất lượng HLS/MP4, kết quả OpenSubtitles/SubDL) vào Clipboard Android.
- **Tự động nạp 02 phụ đề Việt + 01 phụ đề Anh**:
  - Tự động map sang IMDb/TMDB ID và gọi song song **OpenSubtitles** (REST + V3) & **SubDL** (hỗ trợ giải nén `.zip` qua loopback proxy nội bộ).
  - Chọn lọc đúng **2 phụ đề Tiếng Việt** + **1 phụ đề Tiếng Anh** rõ ràng.

## 2. Cấu hình Proxy / Relay & SubDL Key
Mở biểu tượng **Bánh răng ⚙️** của plugin **Koddo** trong CloudStream 4.5.2:
- **Relay / Worker URL**: Tùy chọn nếu nhà mạng chặn `koddo.to` (VD Cloudflare Worker `?url=`).
- **HTTP / SOCKS5 Proxy (`host:port`)**: Tùy chọn route cả API Koddo lẫn luồng stream qua proxy cá nhân.
- **SubDL API Key**: Tùy chọn (lấy miễn phí tại `subdl.com/panel/api`) để mở khóa thêm kho phụ đề SubDL ngoài OpenSubtitles.
