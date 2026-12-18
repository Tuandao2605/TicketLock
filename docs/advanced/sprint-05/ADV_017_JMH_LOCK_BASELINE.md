# ADV-017 — Module JMH và lock baseline

**Trạng thái: DONE** · Hoàn tất ngày 15/12/2026; module riêng `benchmarks/`, giữ một ghế cho mỗi thao tác theo lựa chọn nghiệp vụ của người dùng.

## Phạm vi đã triển khai

- Module Gradle độc lập, Java 21, JMH 1.37; không phụ thuộc backend, Spring, PostgreSQL, Redis hay HTTP.
- `LockBaseline` giữ mảng ghế trong RAM, chia theo show và dùng một `ReentrantLock` cho mỗi show.
- Một đơn vị đo chọn show/ghế, chuyển AVAILABLE → HELD → AVAILABLE trong cùng lock. Mọi thao tác hoàn tất đều nhả ghế, do đó workload kéo dài không cạn ghế và không biến thành phép đo rejection.
- Workload có seed ổn định theo worker, ba phân bố `HOT_SEAT`, `HOT_100`, `UNIFORM`; target được chọn trước khi vào lock.
- JMH reset state mỗi trial/fork. Correctness harness là command riêng, không chạy trong phép đo; nó kiểm tra seed tái lập, miền ghế, workload phân bố và không còn ghế HELD sau tranh chấp.

## Command/result contract

Chạy từ thư mục gốc repository. Wrapper Gradle dùng wrapper hiện có ở `backend/gradlew`, nhưng project được chọn là `benchmarks/` độc lập.

Correctness harness:

```bash
GRADLE_USER_HOME=/tmp/ticketlock-gradle ./backend/gradlew -p benchmarks correctness --args='--workers 16 --operations-per-worker 20000 --shows 8 --seats 5000 --seed 17017'
```

Thành công in một dòng JSON gồm `status`, `seed`, `workers`, `operations`, `successful`, `heldAfterRun`. Mã thoát khác 0 hoặc `status` khác `PASS` nghĩa là invariant thất bại.

JMH JSON raw result (mặc định mô phỏng 8 show, 5.000 ghế/show, seed 17017):

```bash
mkdir -p docs/advanced/sprint-05/adv017-results
GRADLE_USER_HOME=/tmp/ticketlock-gradle ./backend/gradlew -p benchmarks jmh --args='com.ticketlock.benchmarks.LockBaselineBenchmark.holdAndRelease -p distribution=UNIFORM -p showCount=8 -p seatsPerShow=5000 -p hotPoolSeats=100 -p seed=17017 -t 16 -wi 5 -w 1s -i 5 -r 1s -f 3 -rf json -rff ../docs/advanced/sprint-05/adv017-results/adv017-lock-uniform.json'
```

JMH console output reports throughput; `-rf json -rff <path>` writes the raw machine-readable result. Each run must retain its full JSON and record command, JDK, CPU, OS, and date beside interpretation. Use `distribution=HOT_SEAT` or `HOT_100` for the corresponding contention profile. Results from this in-memory microbenchmark are not production capacity estimates.

## Kết quả thực thi

- Correctness harness: `PASS`; seed `17017`, 16 worker, 320.000 thao tác, 320.000 thành công, 0 ghế HELD sau run. Workload được kiểm tra trên cả ba phân bố với cùng seed cho kết quả lặp lại.
- Build: `GRADLE_USER_HOME=/tmp/ticketlock-jmh-gradle ./backend/gradlew -p benchmarks correctness --args='--workers 16 --operations-per-worker 20000 --shows 8 --seats 5000 --seed 17017'` hoàn tất thành công.
- JMH: throughput `42.214.396 ops/s` trung bình, 99,9% CI ± `11.289.680 ops/s`; 15 mẫu qua 3 forks. Đây là lần chạy baseline ban đầu, không phải capacity production; biến động giữa các fork lớn nên cần giữ raw samples khi so sánh.
- Cấu hình: JMH 1.37; OpenJDK 21.0.13.1; Linux x86_64; AMD Ryzen 7 6800H, 8 core / 16 logical CPU; 16 worker; uniform trên 8 show × 5.000 ghế; seed 17017; warmup 5 × 1 s, đo 5 × 1 s, 3 fork.
- Raw result (JMH JSON, gồm từng mẫu theo fork): [adv017-lock-uniform.json](adv017-results/adv017-lock-uniform.json).
- Lệnh JMH đã chạy:

```bash
GRADLE_USER_HOME=/tmp/ticketlock-jmh-gradle ./backend/gradlew -p benchmarks jmh --args='com.ticketlock.benchmarks.LockBaselineBenchmark.holdAndRelease -p distribution=UNIFORM -p showCount=8 -p seatsPerShow=5000 -p hotPoolSeats=100 -p seed=17017 -t 16 -wi 5 -w 1s -i 5 -r 1s -f 3 -rf json -rff ../docs/advanced/sprint-05/adv017-results/adv017-lock-uniform.json'
```

## Nền tảng JMH

JMH yêu cầu annotation processor để tạo mã harness và khuyến nghị project benchmark đứng riêng để giảm nhiễu từ môi trường ứng dụng. Xem [README chính thức của OpenJDK JMH](https://github.com/openjdk/jmh/blob/master/README.md).
