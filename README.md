# FastCam Lite (Camera2 + OpenGL ES 3.0 thuần cho Xiaomi)

Ứng dụng Camera Android siêu nhẹ, mở tức thì, **0 thư viện ngoài**, tối ưu cho điện thoại Xiaomi (Android 10+ / MIUI / HyperOS).

## Triết lý tối ưu
- **Nhẹ nhất:** Không AndroidX, không Jetpack Compose, không Material, không thư viện xử lý ảnh/LUT bên ngoài. Toàn bộ 3D LUT và quay phim được xử lý bằng **OpenGL ES 3.0 thuần**.
- **Mở nhanh nhất:** Khởi chạy `openCamera()` trên `HandlerThread` ưu tiên cao ngay từ `onCreate()` song song với quá trình dựng giao diện.
- **Mượt nhất:** Áp dụng 3D LUT `.cube` real-time 60fps bằng phần cứng GPU (`GL_TEXTURE_3D`), vẽ trực tiếp ra cả màn hình xem trước lẫn luồng quay phim `MediaRecorder`.

## Tính năng
- **Góc siêu rộng 0.5x + 1x + 2x** (tự nhận diện cả logical zoom `< 1x` lẫn ống kính ultrawide physical riêng trên Xiaomi) + chụm 2 ngón zoom mượt.
- **Hỗ trợ 3D LUT (`.cube`):**
  - Bấm biểu tượng bảng màu (góc phải trên) để mở thanh chọn LUT, bấm **+ LUT** để nhập bất kỳ file `.cube` nào từ điện thoại (nhấn giữ vào tên LUT để xóa).
  - Tích hợp sẵn 2 preset siêu nhẹ (`Film`, `B&W`) để thử ngay.
  - Áp dụng **real-time** cho cả xem trước, chụp ảnh và **quay phim**.
- **Chế độ Quay phim (Video):** Chuyển đổi nhanh `ẢNH / VIDEO`, hỗ trợ quay FullHD có LUT & đúng tỷ lệ (`1080x1440` cho `3:4`, `1080x1080` cho `1:1`), hỗ trợ bật đèn pin khi quay và hiển thị bộ đếm thời gian.
- **Lưới 3x3:** Bật/tắt trực tiếp trên thanh trên cùng, tự động căn khớp theo khung `3:4` hoặc `1:1`.
- **Điều chỉnh tỷ lệ (`3:4` / `1:1`):** Áp dụng đồng bộ cho khung ngắm, ảnh chụp và video quay.
- **Các tính năng cơ bản:** Flash (`Auto/On/Off`), chạm lấy nét + vuốt dọc chỉnh EV, đảo camera trước/sau, chụp/quay bằng phím âm lượng, thumbnail mở nhanh bằng Thư viện mặc định.

## Cách build ra file `.apk`
### Cách 1: Dùng Android Studio
1. Mở thư mục dự án bằng **Android Studio**.
2. Chạy lệnh trong Terminal của Android Studio:
   ```bash
   ./gradlew :app:assembleRelease
   ```
3. File APK release siêu nhẹ sẽ nằm tại: `app/build/outputs/apk/release/app-release.apk`

### Cách 2: Không cần cài Android Studio (GitHub Actions)
1. Đẩy thư mục này lên GitHub.
2. Vào tab **Actions → Build FastCam APK → Run workflow**.
3. Tải artifact `FastCam-release-apk` về cài lên điện thoại Xiaomi.
