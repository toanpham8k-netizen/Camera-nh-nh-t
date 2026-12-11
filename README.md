# FastCam Lite (Camera2 thuần cho Xiaomi)

Ứng dụng Camera Android siêu nhẹ, mở tức thì, tối ưu cho điện thoại Xiaomi (Android 10+ / MIUI / HyperOS).

## Triết lý tối ưu
- **Nhẹ nhất:** 0 thư viện ngoài (không AndroidX, không Jetpack Compose, không Material, không Glide/Coil). Bản release minify bằng R8 chỉ vài trăm KB.
- **Mở nhanh nhất:** Gọi `openCamera()` trên luồng nền ưu tiên cao ngay trong `onCreate()` song song với quá trình dựng giao diện.
- **Mượt nhất:** Dùng `SurfaceView` (độ trễ thấp hơn `TextureView`), giới hạn preview tối ưu 60fps, lưu ảnh JPEG + tạo thumbnail hoàn toàn trên luồng nền riêng, không chặn khung hình khi bấm chụp liên tiếp.

## Tính năng
- Chụp ảnh JPEG độ phân giải cao (4:3 chuẩn cảm biến), hỗ trợ chụp bằng phím **Tăng/Giảm âm lượng**.
- Đảo camera trước / sau.
- Flash: **Auto / On / Off**.
- Chạm lấy nét (**Tap-to-focus**) + vuốt lên/xuống ngay sau khi chạm để chỉnh độ sáng (**EV**).
- **Zoom mượt** bằng chụm 2 ngón tay + dải nút chuyển nhanh ống kính (**0.6x / 1x / 2x** tự nhận diện theo phần cứng Xiaomi).
- Thumbnail góc trái dưới xem nhanh ảnh vừa chụp và mở thẳng bằng Thư viện (Gallery) mặc định.

## Cách build ra file `.apk`
### Cách 1: Dùng Android Studio (khuyên dùng nếu build trên máy)
1. Mở thư mục dự án bằng **Android Studio** (Gradle sẽ tự tải SDK 35 & build tools).
2. Chạy lệnh trong Terminal của Android Studio:
   ```bash
   ./gradlew :app:assembleRelease
   ```
3. File APK siêu nhẹ sẽ nằm tại:
   `app/build/outputs/apk/release/app-release.apk`

### Cách 2: Không cần cài Android Studio (dùng GitHub Actions có sẵn)
1. Đẩy thư mục này lên một repo GitHub.
2. Vào tab **Actions → Build FastCam APK → Run workflow**.
3. Tải file `FastCam-release-apk` về và chép sang điện thoại Xiaomi để cài đặt.
