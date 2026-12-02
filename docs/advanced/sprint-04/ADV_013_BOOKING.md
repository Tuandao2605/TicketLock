# ADV-013 — Booking gắn reservation

**Trạng thái: DONE** — triển khai và kiểm thử ngày 02/12/2026 theo các quyết định nghiệp vụ của người dùng.

- Booking tạo từ reservation HELD thuộc chính customer trước deadline, không confirm/sold, không thanh toán, không phát vé và không gia hạn hold. Giá và currency lấy từ snapshot reservation.
- V8 giới hạn duy nhất một booking cho mỗi reservation. Một key mới cho reservation đã có booking trả 409 `BOOKING_EXISTS`. Key cũ cùng payload replay kết quả tạo ban đầu; key cũ khác payload trả 409. Kết quả tạo/tra cứu theo key lưu bền trong PostgreSQL, lock theo principal + operation + key, đang xử lý trả 202.
- Create khóa show rồi reservation theo cùng thứ tự lifecycle; kiểm tra ownership và deadline sau khóa, ghi booking và kết quả idempotency trong cùng transaction. Read/list theo owner; chỉ CUSTOMER, yêu cầu CSRF khi POST, từ chối field lạ.
- Detail/list tính trạng thái từ reservation và Clock: trước deadline HELD là PENDING; tại/sau deadline hoặc EXPIRED là EXPIRED; RELEASED là CANCELLED. Replay phản ánh kết quả tạo ban đầu. Logout không xóa booking.
- PostgreSQL thật: test cạnh tranh hai key, deadline, replay, snapshot giá, owner, role, CSRF, input, logout và migration; toàn bộ test backend thành công. Trạng thái sau thanh toán chưa được mô hình hóa ở sprint này; ADV-034 trở đi cần bổ sung trước khi confirm reservation gắn booking.
