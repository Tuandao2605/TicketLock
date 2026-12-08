# ADV-015 — Recovery từ PostgreSQL và kiểm thử crash

**Trạng thái: DONE** — triển khai và kiểm thử ngày 08/12/2026.

- PostgreSQL tiếp tục là nguồn sự thật. Không giữ trạng thái hold trong bộ nhớ để cần khôi phục sau restart.
- Trước khi Spring Boot báo sẵn sàng, recovery đọc các reservation `HELD` đã tới hạn và chuyển reservation cùng toàn bộ ghế về `EXPIRED`/`AVAILABLE` trong transaction. Hold còn hạn được giữ nguyên. Nếu recovery lỗi, ứng dụng không mở cổng lệnh và startup thất bại.
- Trong lúc recovery, lệnh tạo hold, lifecycle mutation và tạo booking bị chặn bằng HTTP 503 `RECOVERY_IN_PROGRESS`; truy vấn đọc vẫn dùng dữ liệu PostgreSQL. Cổng chỉ mở sau khi không còn hold quá hạn.
- Job hết hạn định kỳ giữ nguyên vai trò dọn dẹp sau startup; lỗi từng reservation không làm mất log hoặc báo thành công.
- Kiểm thử gây lỗi commit bằng deferred constraint trigger PostgreSQL, rồi mô phỏng mất response sau commit ở phía test. Trước commit, hold và idempotency record cùng rollback; sau commit, retry cùng key/payload đọc lại đúng reservation đã commit, không tạo hold thứ hai. Không cần fault injector trong production.
- Không thêm migration/schema mới.

## Kiểm tra trạng thái sau restart

Chạy truy vấn chỉ đọc cho một reservation ID:

```bash
psql "$DATABASE_URL" -v reservation_id="<reservation-uuid>" -f scripts/inspect-reservation.sql
```

Truy vấn hiển thị trạng thái/deadline reservation, booking liên kết, và trạng thái ghế hiện hành. Nếu `expiry_due` là `true` sau khi ứng dụng đã sẵn sàng, cần điều tra vì recovery không hoàn tất đúng invariant.

## Bằng chứng kiểm thử

- `./gradlew test --tests com.ticketlock.reservation.ReservationIntegrationTests` — thành công trên PostgreSQL/Redis test riêng.
- Kiểm thử cover hold đã commit trước lần recovery, deadline đã qua, đóng lệnh trong thời gian recovery, giải phóng ghế hết hạn, lỗi commit PostgreSQL và replay cùng key khi response bị mất sau commit.
- Toàn bộ backend test suite được chạy trên cùng PostgreSQL/Redis test riêng sau triển khai.
