# Frontend

Ứng dụng React dùng Vite. Từ thư mục `frontend`, chạy `npm ci`, sau đó dùng `npm run dev` để phát triển, `npm test` để kiểm thử và `npm run build` để kiểm tra TypeScript rồi build.

Cấu trúc mã nguồn:

```text
src/
  main.tsx                 Khởi tạo React và CSS chung
  app/                     Chọn trang và điều phối ứng dụng
  features/
    auth/                  Đăng nhập, đăng ký
    booking/               Giữ ghế, booking, API và kiểm thử liên quan
    events/                Sự kiện, suất diễn và sơ đồ ghế
    home/                  Trang chủ
    profile/               Hồ sơ người dùng
  shared/
    api/                   Tiện ích HTTP/CSRF dùng chung
    components/            Giao diện dùng chung và hiệu ứng nền
    hooks/                 Hook dùng chung
    styles/                CSS toàn ứng dụng
    types.ts               Kiểu dữ liệu được dùng giữa các tính năng
tests/                     Kiểm thử giao diện kết hợp nhiều tính năng
```

Các component React dùng TSX; một số tiện ích và test vẫn dùng JavaScript. Kiểm thử chạy bằng Node và jsdom; không thay thế kiểm thử trình duyệt cùng backend thật.
