# ADV-010 — Expire, release và confirm

**Trạng thái:** DONE — đã triển khai và kiểm thử PostgreSQL ngày 28/11/2026; đóng theo yêu cầu người dùng ngày 01/12/2026.

- V6 bổ sung trạng thái HELD/RELEASED/EXPIRED/CONFIRMED và version reservation, mặc định HELD/version 0 cho reservation V5 hiện có. Không sửa migration cũ.
- Service nội bộ nhận reservation ID và version; caller chịu trách nhiệm xác thực và phân quyền. Hold mới trả version 0. Lệnh chỉ đổi trạng thái khi reservation còn HELD, version khớp và toàn bộ ghế vẫn thuộc reservation đó. Lệnh cũ hoặc lặp trả `STALE`, không tạo chuyển trạng thái mới. Ghế, reservation và version snapshot show được cập nhật trong cùng transaction.
- Theo contract, confirm chỉ hợp lệ khi `now < expiresAt`; ở đúng deadline trả `EXPIRED` ngay cả khi worker chưa chạy. Expire trước deadline trả `NOT_DUE`. Release có thể dọn hold còn HELD kể cả sau deadline, và ghi trạng thái RELEASED. Các lệnh lấy thời gian từ `Clock` của server sau khi đã lấy khóa; hold mới dùng cùng Clock. Các instance cần đồng bộ đồng hồ hệ điều hành.
- Worker chạy mỗi 30 giây, xử lý tối đa 100 ứng viên mỗi lượt; cấu hình bằng `ticketlock.reservation.expiry-interval-ms` và `ticketlock.reservation.expiry-batch-size` (1–1000). Worker lấy version rồi kiểm tra lại deadline/trạng thái dưới khóa; chạy lặp và nhiều instance an toàn. Ghế hết hạn có thể vẫn hiển thị HELD đến khi worker dọn; confirm vẫn bị từ chối.
- Lệnh chạy transaction độc lập `REQUIRES_NEW`, chỉ trả sau commit; caller không được giữ khóa show trước khi gọi. Không dùng confirm này để tạo booking: theo quyết định ADV-013, ghế tiếp tục HELD và chỉ confirm sau thanh toán ở giai đoạn sau.
- Không có endpoint mới; ownership và idempotency thuộc ADV-011–012. Confirm chỉ chuyển trạng thái inventory, không thực hiện thanh toán.
- Test PostgreSQL bao gồm đúng deadline/trước deadline, confirm/expire cạnh tranh, worker chạy lặp, lệnh cũ sau hold mới, rollback và migration.
