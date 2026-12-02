# ADV-011 — Idempotency tạo reservation

**Trạng thái:** DONE — đã triển khai và kiểm thử PostgreSQL ngày 29/11/2026; đóng theo yêu cầu người dùng ngày 01/12/2026.

- `POST /api/v1/reservations` và `GET /api/v1/reservation-requests` yêu cầu session CUSTOMER; POST yêu cầu CSRF. Owner lấy từ principal UUID, không nhận từ body. ADV-012 đã bổ sung endpoint đọc/hủy reservation.
- Header `Idempotency-Key` theo schema 1–128 ký tự ASCII; database chỉ lưu SHA-256 của key, theo owner và operation tạo reservation. Fingerprint gồm show ID và tập show-seat ID đã kiểm tra, sắp xếp. Key giống payload khác trả 409; input sai không tạo record.
- Khóa advisory theo transaction phân biệt principal/key; yêu cầu hoặc tra cứu đồng thời khi khóa đang giữ trả 202 PENDING với Retry-After. Khóa được PostgreSQL tự giải phóng khi transaction kết thúc hoặc connection mất. Khóa không phải hàng đợi, va chạm khóa 64-bit hiếm có thể gây PENDING tạm thời cho key khác.
- Reservation, ghế và kết quả cuối cùng commit trong một transaction. Crash trước commit rollback tất cả; client có thể thấy 404 trong quá trình phục hồi và phải retry cùng key. Sau commit, retry và tra cứu trả kết quả ban đầu; kết quả thành công trả snapshot HELD lúc tạo dù trạng thái reservation có thể đã đổi. Lỗi nghiệp vụ cuối được lưu cùng mã HTTP, code, message và trace ID gốc. Lỗi hạ tầng rollback, không được coi là kết quả cuối.
- V7 lưu kết quả không thời hạn (đáp ứng tối thiểu 24 giờ), chưa có xóa tự động; cần chính sách lưu trữ trước khi triển khai cleanup. Không log key đầy đủ. Cấu hình xử lý hold nội bộ tham gia transaction idempotency, còn `hold()` độc lập trước đây vẫn trả sau commit.
- Kiểm thử PostgreSQL/MockMvc gồm replay, cùng key khác payload, giữ lỗi cuối, cách ly owner, role và CSRF, hai request cùng key, PENDING, tra cứu sau commit, và rollback lỗi tại commit. Migration cài mới và baseline được kiểm tra.
