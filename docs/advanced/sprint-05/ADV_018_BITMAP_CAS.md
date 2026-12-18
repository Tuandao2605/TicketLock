# ADV-018 — CAS một ghế trên bitmap word

**Trạng thái: DONE** · Hoàn tất ngày 17/12/2026; prototype chỉ nằm trong module benchmark, chưa tích hợp vào production.

## Thiết kế

- `BitmapCasEngine` lưu AVAILABLE/HELD trong `AtomicLongArray`; mỗi bit đại diện một ghế. Claim một ghế CAS đúng một word, còn release chỉ clear bit của ghế đó bằng CAS loop để không ghi đè bit ghế lân cận.
- Mỗi claim có token bất biến theo identity tham chiếu và version tăng đơn điệu theo slot. Release dùng compare-and-set token hiện hành về rỗng trước khi clear bit, nên stale release không thể clear claim mới sau khi tái sử dụng ghế.
- Mỗi benchmark operation giữ rồi nhả một ghế trong RAM. `SAME_WORD` cho mỗi worker một bit khác nhau trong cùng word; `DIFFERENT_WORD` đặt worker trên word khác nhau. JMH auxiliary counters ghi tổng CAS retry, hold thành công và hold bị từ chối.
- Không có thao tác nhóm ghế và không có CAS nhiều word. Đây là prototype benchmark, không phải transaction nhóm hoặc production code.

## Correctness harness

Lệnh chạy từ repo root:

```bash
GRADLE_USER_HOME=/tmp/ticketlock-jmh-gradle ./backend/gradlew -p benchmarks correctness --args='--workers 16 --operations-per-worker 20000 --shows 8 --seats 5000 --seed 18018'
```

Kết quả: `PASS`, `bitmapChecks=PASS`; 320.000/320.000 thao tác lock baseline thành công và không còn ghế HELD. Bitmap harness xác nhận hai luồng tranh một ghế chỉ có một claimant, ghế lân cận trong cùng word không bị mất bit, stale release bị từ chối sau khi tái sử dụng slot, version tăng khi cấp lại và claim hiện hành vẫn nhả ghế đúng.

## JMH result

Lệnh đã chạy (16 worker; 5 warmup × 1 s; 5 measurement × 1 s; 3 fork):

```bash
GRADLE_USER_HOME=/tmp/ticketlock-jmh-gradle ./backend/gradlew -p benchmarks jmh --args='com.ticketlock.benchmarks.BitmapCasBenchmark.holdAndRelease -p sharing=SAME_WORD,DIFFERENT_WORD -p showCount=1 -p seatsPerShow=32768 -t 16 -wi 5 -w 1s -i 5 -r 1s -f 3 -rf json -rff ../docs/advanced/sprint-05/adv018-results/adv018-cas-word-sharing-v2.json'
```

| Kiểu truy cập | Throughput trung bình | CAS retry tổng | Hold thành công tổng | Hold bị từ chối |
| --- | ---: | ---: | ---: | ---: |
| Cùng word (`SAME_WORD`) | 3.830.467 ops/s | 347.204.104 | 57.936.458 | ≈ 0 |
| Khác word (`DIFFERENT_WORD`) | 26.513.541 ops/s | ≈ 0 | 399.664.310 | ≈ 0 |

Kết quả thô đầy đủ theo từng fork: [adv018-cas-word-sharing-v2.json](adv018-results/adv018-cas-word-sharing-v2.json). Mẫu chạy sơ bộ [adv018-cas-word-sharing.json](adv018-results/adv018-cas-word-sharing.json) dùng bộ đếm identity toàn cục; nó đã được thay bằng token theo slot và không dùng để diễn giải bảng trên.

Đây là một baseline ban đầu, không phải kết luận hiệu năng tổng quát. Cùng word có CAS cạnh tranh trên cùng word bitmap và cập nhật version ở các slot gần nhau trong `AtomicLongArray`, nên phép đo cũng có thể chịu false sharing trên metadata. Throughput khác word có CI 99,9% rộng do dao động giữa các fork. Cần dùng cùng cấu hình, JDK và máy khi so sánh tiếp; kết quả không dự báo capacity production.
