<div align="center">

<img src="logo.png" alt="Lotus Stream" width="140">

# Lotus Stream

**Kho nguồn phim Việt cho Cloudstream: gọn, nhanh, đầy đủ Vietsub, Thuyết minh, Lồng tiếng.**

[![Thêm vào Cloudstream](https://img.shields.io/badge/Th%C3%AAm%20v%C3%A0o-Cloudstream-7c3aed?style=for-the-badge)](https://cloudstream.on.fleek.co/repo/?https://raw.githubusercontent.com/khanh71/cs3/main/repo.json)

</div>

---

## Điểm nổi bật

- **Nhiều nguồn trong một kho:** Nguồn C, KKPhim, VSMOV; cài nguồn nào dùng nguồn đó.
- **Nội dung đa dạng:** phim lẻ, phim bộ, anime, phim châu Á.
- **Phụ đề và âm thanh:** Phụ đề, Thuyết minh, Lồng tiếng; VSMOV hỗ trợ phụ đề rời.
- **Lọc quảng cáo HLS** và phát mượt trên điện thoại, Android TV, Google TV, Fire TV (Android 5.0+).

## Cài đặt nhanh

### Cách 1: Một chạm

Trên thiết bị đã cài Cloudstream, mở liên kết này:

👉 **[Thêm Lotus Stream vào Cloudstream](https://cloudstream.on.fleek.co/repo/?https://raw.githubusercontent.com/khanh71/cs3/main/repo.json)**


### Cách 2: Nhập URL thủ công

1. Mở **Cloudstream → Cài đặt → Tiện ích mở rộng → Thêm kho lưu trữ**.
2. Dán URL:

```text
https://raw.githubusercontent.com/khanh71/cs3/main/repo.json
```

3. Mở kho **Lotus Stream**, cài các nguồn mong muốn rồi chọn nguồn ở trang chủ.

## Các nguồn

| Nguồn | Website |
|---|---|
| Nguồn C | phim.nguonc.com |
| KKPhim | kkphim1.com |
| VSMOV | vsmov.com |

## Phát triển

```bash
./gradlew make makePluginsJson
```

Mỗi nguồn là một module Gradle (`NguonC`, `KKPhim`, `VSMOV`) dùng chung mã trong `shared/`. Package gốc: `com.lotusstream`. CI tự build và đẩy `.cs3` cùng `plugins.json` lên nhánh `builds`. Xem thêm [SOURCE_ADAPTER_GUIDE.md](SOURCE_ADAPTER_GUIDE.md) để thêm nguồn mới.

## Lưu ý

Dự án chỉ tổng hợp liên kết từ các nguồn công khai và không lưu trữ nội dung video.