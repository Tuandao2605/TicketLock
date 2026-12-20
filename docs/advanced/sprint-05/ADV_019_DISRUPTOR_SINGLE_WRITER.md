# ADV-019 — Disruptor single-writer prototype

**Trạng thái: DONE** · Hoàn tất ngày 18/12/2026; chỉ nằm trong module benchmark, chưa tích hợp vào API.

## Thiết kế

- Dùng LMAX Disruptor 4.0.0. Mỗi show có ring buffer hữu hạn, producer type `MULTI` và đúng một `EventHandler` sở hữu state của show. Wait strategy cố định là `BlockingWaitStrategy`.
- Producer gửi command bất biến: mảng ghế được copy khi tạo command; producer chỉ nhận `Submission` và response, không có tham chiếu tới mảng state của writer.
- Writer xử lý nhóm ghế theo hai lượt trong cùng command: kiểm tra toàn bộ ghế trước, chỉ khi tất cả còn trống mới cập nhật tất cả. Nhóm giao nhau nhận conflict mà không giữ một phần.
- Snapshot được tạo trên writer qua command riêng và trả về danh sách bất biến. Event slot được clear sau khi xử lý để không giữ command/result khi ring quay vòng.
- Lựa chọn queue full theo yêu cầu người dùng ngày 18/12/2026: **fail-fast**. `tryPublishEvent` trả `QUEUE_FULL` ngay khi không có slot; không chờ và không retry producer.
- Lỗi command được gửi lại qua response, ghi vào failure counter/last failure; event slot được clear và consumer tiếp tục xử lý command sau đó.

## Correctness harness

Lệnh từ repo root:

```bash
GRADLE_USER_HOME=/tmp/ticketlock-jmh-gradle ./backend/gradlew -p benchmarks correctness --args='--workers 16 --operations-per-worker 20000 --shows 8 --seats 5000 --seed 19019'
```

Kết quả: `PASS`, `bitmapChecks=PASS`, `disruptorChecks=PASS`; 320.000/320.000 thao tác baseline hoàn tất. Harness Disruptor xác nhận:

- ring đầy bị từ chối ngay với `QUEUE_FULL`;
- nhóm ghế giao nhau không để lại trạng thái giữ một phần;
- snapshot an toàn và không sửa được;
- exception được trả cho producer, được ghi nhận, rồi writer tiếp tục nhận command;
- 8 producer chạy đồng thời qua 1.600 lệnh hold/release nhóm, tái sử dụng ring slot và kết thúc với snapshot trống.

## JMH result

Lệnh đã chạy ở cả hai lần đo: 16 producer, một writer, ring capacity 1.024, 5 warmup × 1 s, 5 measurement × 1 s, 3 fork. Lần chạy lại ngày 21/12/2026 dùng code sau khi giới hạn group tối đa 6 ghế và đổi kiểm tra ghế trùng sang so sánh trong group, tránh cấp mảng theo tổng ghế mỗi lần submit.

```bash
GRADLE_USER_HOME=/tmp/ticketlock-jmh-gradle ./backend/gradlew -p benchmarks jmh --args='com.ticketlock.benchmarks.DisruptorSingleWriterBenchmark.holdAndRelease -p groupSize=1,4 -p ringCapacity=1024 -p seatsPerShow=32768 -t 16 -wi 5 -w 1s -i 5 -r 1s -f 3 -rf json -rff ../docs/advanced/sprint-05/adv019-results/adv019-disruptor-hold-release-20261221.json'
```

| Kích thước nhóm | Lần 18/12 (nhóm/s) | Chạy lại 21/12 (nhóm/s) | Queue full ở lần chạy lại | Conflict ở lần chạy lại |
| ---: | ---: | ---: | ---: | ---: |
| 1 ghế | 353.305 | 483.988 | 0 | 0 |
| 4 ghế | 385.012 | 467.377 | 0 | 0 |

Raw JMH JSON theo fork: [lần 18/12](adv019-results/adv019-disruptor-hold-release.json), [chạy lại 21/12](adv019-results/adv019-disruptor-hold-release-20261221.json). Throughput lần chạy lại cao hơn ở cấu hình nhóm 1 và 4; hai lần chạy diễn ra khác ngày nên đây chưa phải phép đo kiểm soát để quy toàn bộ chênh lệch cho thay đổi cấp phát. Đây là round-trip command benchmark với `CompletableFuture`, không phải throughput của API hay production capacity. Group size 1 và 4 là hai workload khác nhau; không diễn giải số đo nhóm 4 thành giao dịch nhóm lớn nói chung.

## API tham khảo

LMAX ghi nhận constructor Disruptor mặc định producer type `MULTI`; API `tryPublishEvent` trả `false` khi thiếu capacity. Ring buffer yêu cầu kích thước lũy thừa của 2. Xem [Release 4.0.0](https://github.com/LMAX-Exchange/disruptor/releases), [Disruptor user guide](https://github.com/LMAX-Exchange/disruptor/blob/master/src/docs/asciidoc/en/user-guide/10_using_the_disruptor.adoc) và [RingBuffer API](https://github.com/LMAX-Exchange/disruptor/blob/master/src/main/java/com/lmax/disruptor/RingBuffer.java).
