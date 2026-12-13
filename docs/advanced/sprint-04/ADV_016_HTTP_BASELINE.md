# ADV-016 — Baseline HTTP và demo M1

**Trạng thái: DONE** · Đo ngày 12/12/2026 trên môi trường test cô lập.

## Kết quả

Một run gồm 3 iteration cho mỗi workload, mỗi iteration 2.000 request đồng thời với 32 worker. Mỗi show có 5.000 ghế đã publish. Các throughput dưới đây là median của 3 iteration; p95 cũng là median p95 của từng iteration

| Workload                                          | Request/s | Hold thành công/s |      Thành công |             Conflict | p95 latency |
| ------------------------------------------------- | --------: | ----------------: | --------------: | -------------------: | ----------: |
| Hot-seat: mọi request nhắm một ghế                |   461,563 |             0,231 | 1/2.000 (0,05%) | 1.999/2.000 (99,95%) |  100,277 ms |
| Uniform: chọn ngẫu nhiên có hoàn lại từ 5.000 ghế |   150,456 |           124,277 |          82,15% |               17,85% |  261,692 ms |

Request/s bao gồm request nhận conflict; hold thành công/s chỉ đếm HTTP 201. Mọi response trong workload là HTTP 201 hoặc 409. Trong mỗi workload/iteration, số ghế `HELD`, reservations, reservation_seats và reservation id duy nhất trên ghế HELD đều bằng số response 201. Cả 6 invariant đều đạt.

## Lock wait

Đọc `pg_stat_activity` mỗi 50 ms trong lúc tải; waiter là backend PostgreSQL đang hoạt động với `wait_event_type='Lock'`. Đỉnh quan sát là 9 waiter đồng thời. Tổng thời gian lock wait lấy mẫu, cộng theo backend và là lower bound, nằm trong khoảng 27.150–36.600 ms cho hot-seat và 61.400–102.150 ms cho uniform ở từng iteration. Lấy mẫu bỏ lỡ các lần chờ ngắn hơn khoảng lấy mẫu, nên đây không phải tổng thời gian lock chính xác; cách cộng theo backend cũng không phải độ trễ end-to-end.

## Môi trường và giới hạn

- Máy: AMD Ryzen 7 6800H, 8 core / 16 logical CPU; Linux x86_64; RAM khả dụng tại thời điểm đo khoảng 22 GiB.
- Ứng dụng Spring Boot chạy local, Java 21.0.13.1; PostgreSQL 17.12 và Redis 7.4 trong Docker; Docker Engine 29.2.1. Benchmark client chạy Python 3.12.3 cùng máy.
- PostgreSQL/Redis dùng `compose.test.yaml`, dữ liệu trên tmpfs; app, DB, Redis và client cùng máy. Không có giới hạn CPU/RAM container. Kết quả này là baseline phát triển, không dự báo trực tiếp tải hoặc capacity production.
- Workload hot-seat cùng lúc đua một ghế. Uniform chọn ghế ngẫu nhiên có hoàn lại nên có thể có nhiều request nhắm cùng ghế; conflict là kết quả mong đợi. Không đo mở rộng nhiều node, mạng ngoài máy, thời gian checkout hoặc thanh toán.
- M1 chạy luồng tạo event/show, publish ghế và giữ ghế qua API; chỉ gọi endpoint reservation. Không gọi payment provider hay sandbox và không tạo trạng thái “đã thanh toán”.

## Tái lập

Tại thư mục gốc repo:

```bash
docker compose -f compose.test.yaml up -d --wait
cd backend
GRADLE_USER_HOME=/tmp/ticketlock-gradle \
DB_HOST=127.0.0.1 DB_PORT=15432 DB_NAME=ticketlock_test \
DB_USERNAME=ticketlock_test DB_PASSWORD=ticketlock_test_password \
REDIS_HOST=127.0.0.1 REDIS_PORT=16380 REDIS_PASSWORD=ticketlock_test_password \
./gradlew bootRun --args='--logging.level.root=INFO --logging.level.org.hibernate.SQL=OFF'
```

Trong terminal khác ở repo root:

```bash
ADV016_APPLICATION_JAVA_VERSION=21.0.13.1 python3 scripts/adv016_http_baseline.py
```

Mặc định script warm-up riêng, chạy 3 iteration × 2 workload × 2.000 request, với 32 worker, 5.000 ghế và seed 16016. PostgreSQL test phải đang chạy; script tạo admin local trong DB test và đăng ký customer riêng theo run. Kết quả chính được lưu tại `adv016-results/adv016-20261212T081535Z-summary.json` và `adv016-results/adv016-20261212T081535Z-requests.csv`.

## Bằng chứng

- Summary JSON lưu cấu hình, từng iteration, success/conflict, p50/p95/p99/max, invariant, số liệu lock wait và môi trường runtime của benchmark client.
- CSV lưu status và latency từng request.
- Thư mục `adv016-results/` là bằng chứng run; các lần thử trước khi đủ cấu hình 6 workload đã bị loại khỏi kết quả.

---

## Bổ sung kịch bản tranh 100 ghế (`hot-100`, đo ngày 13/12/2026)

Để quan sát rõ ngưỡng trung gian giữa tranh 1 ghế (`hot-seat`) và chọn đều 5.000 ghế (`uniform`), [adv016_http_baseline.py](../../../scripts/adv016_http_baseline.py) được bổ sung kịch bản **`hot-100`**: **2.000 request** đồng thời (32 worker) chọn ngẫu nhiên có hoàn lại trong **100 ghế nóng đầu tiên** của show 5.000 ghế (`--scenarios hot-seat,hot-100,uniform`, `--hot-pool-seats 100`).

Kết quả run đầy đủ cả 3 workload (`3 iteration × 3 workload`, lưu tại `adv016-results/adv016-20261213T045400Z-summary.json` và `adv016-results/adv016-20261213T045400Z-requests.csv`):

| Workload | Request/s | Hold thành công/s | Thành công | Conflict | p95 latency | Lock wait (lower bound / peak) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `hot-seat` (2.000 req / 1 ghế) | 572,107 | 0,286 | 1/2.000 (0,05%) | 1.999/2.000 (99,95%) | 68,496 ms | 14.650–38.900 ms / 9 waiter |
| **`hot-100` (2.000 req / 100 ghế)** | **794,310** | **39,715** | **100/2.000 (5,00%)** | **1.900/2.000 (95,00%)** | **75,977 ms** | **16.250–42.600 ms / 9 waiter** |
| `uniform` (2.000 req / 5.000 ghế) | 218,213 | 180,244 | 82,15% | 17,85% | 166,606 ms | 28.150–91.850 ms / 9 waiter |

Cả **9/9 iteration** đều chỉ trả HTTP `201` hoặc `409` và đạt trọn vẹn các DB invariant (riêng `hot-100` ở cả 3 iteration đều giữ sạch 100/100 ghế: `held_seats == reservations == reservation_seats == distinct_holds == 100`).

Lệnh chạy riêng bài test 100 ghế:

```bash
ADV016_APPLICATION_JAVA_VERSION=21.0.13.1 python3 scripts/adv016_http_baseline.py --scenarios hot-100 --hot-pool-seats 100
```
