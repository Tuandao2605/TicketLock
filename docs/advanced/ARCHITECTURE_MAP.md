# Bản đồ Kiến trúc TicketLock (Hiện trạng đến Sprint 4 / M1)

Tài liệu này gom toàn bộ hệ thống hiện tại thành **4 sơ đồ trực quan** và **1 bảng bắt bệnh nhanh**, giúp bạn nhìn một lượt là nắm trọn dự án từ Frontend → Backend → Database.

---

## 1. Kiến trúc tổng thể & Ranh giới Module

```mermaid
flowchart TB
    Browser["Trình duyệt (React 19 + sessionStorage + Web Locks)"]
    Nginx["Nginx Reverse Proxy (Security Headers + /api & /me)"]

    subgraph Backend["Spring Boot Modular Monolith (1 Deploy)"]
        Trace["ApiTraceFilter (X-Trace-Id)"]
        Sec["SecurityConfig (Session/CSRF + JWT Chain)"]
        Err["ApiExceptionHandler (400 / 404 / 409 / 503)"]

        Auth["Module: auth"]
        User["Module: user (UserAccounts)"]
        Event["Module: event"]
        Inv["Module: inventory (ShowSeatLayout)"]
        Res["Module: reservation (ReservationBookingAccess)"]
        Book["Module: booking"]
    end

    Redis[("Redis 7.4 (HTTP Session)")]
    PG[("PostgreSQL 17 (V1 - V8)")]

    Browser --> Nginx
    Nginx --> Trace
    Trace --> Sec
    Sec --> Auth
    Sec --> User
    Sec --> Event
    Sec --> Res
    Sec --> Book

    Auth -->|qua interface UserAccounts| User
    Event -->|qua interface ShowSeatLayout| Inv
    Book -->|qua interface ReservationBookingAccess| Res

    Sec -.-> Redis
    Auth --> PG
    User --> PG
    Event --> PG
    Inv --> PG
    Res --> PG
    Book --> PG
```

### Nguyên tắc ranh giới hiện tại
- **Không gọi chéo Repository giữa các module:**
  - `auth` → `user` qua [UserAccounts.java](../../backend/src/main/java/com/ticketlock/user/api/UserAccounts.java)
  - `event` → `inventory` qua [ShowSeatLayout.java](../../backend/src/main/java/com/ticketlock/event/api/ShowSeatLayout.java)
  - `booking` → `reservation` qua [ReservationBookingAccess.java](../../backend/src/main/java/com/ticketlock/reservation/api/ReservationBookingAccess.java)
- **Tầng Service sạch Web Security:** Mọi service nghiệp vụ (`BookingService`, `OwnedReservationService`, `UserService`) nhận `ownerId` tường minh từ Controller; `@PreAuthorize` và `Authentication` nằm ở Controller.

---

## 2. Sơ đồ Database (`V1` → `V8`) & Quyền sở hữu

```mermaid
erDiagram
    app_users ||--o{ refresh_tokens : "user_id"
    events ||--o{ shows : "event_id"
    events ||--o{ seats : "event_id"
    shows ||--o{ show_seats : "show_id"
    seats ||--o{ show_seats : "seat_id"
    shows ||--o{ reservations : "show_id"
    reservations ||--o{ show_seats : "reservation_id"
    reservations ||--o{ reservation_seats : "reservation_id"
    show_seats ||--o{ reservation_seats : "show_seat_id"
    reservations ||--o| bookings : "reservation_id (unique)"
    reservations ||--o{ reservation_requests : "idempotency"
    bookings ||--o{ booking_requests : "idempotency"

    app_users {
        uuid id PK
        varchar email UK
        varchar role "ADMIN | CUSTOMER"
    }
    shows {
        uuid id PK
        varchar status "DRAFT | PUBLISHED | CANCELLED"
        timestamptz sales_opened_at
        bigint seat_map_version
    }
    show_seats {
        uuid id PK
        varchar status "AVAILABLE | HELD | SOLD"
        uuid reservation_id FK
        bigint price_amount
        bigint version
    }
    reservations {
        uuid id PK
        uuid owner_id
        varchar status "HELD | RELEASED | EXPIRED | CONFIRMED"
        timestamptz expires_at
        bigint total_amount
        bigint version
    }
    bookings {
        uuid id PK
        uuid reservation_id UK
        uuid owner_id
    }
```

| Module | Bảng sở hữu | Migration |
|---|---|---|
| `user` | `app_users` | [V1__mini_schema.sql](../../backend/src/main/resources/db/migration/V1__mini_schema.sql) |
| `auth` | `refresh_tokens` | [V1__mini_schema.sql](../../backend/src/main/resources/db/migration/V1__mini_schema.sql) |
| `event` | `events`, `shows`, `seats` | [V2](../../backend/src/main/resources/db/migration/V2__event_show.sql), [V3](../../backend/src/main/resources/db/migration/V3__seat_inventory.sql), [V4](../../backend/src/main/resources/db/migration/V4__show_seat_prices.sql) |
| `inventory` | `show_seats` | [V3](../../backend/src/main/resources/db/migration/V3__seat_inventory.sql), [V4](../../backend/src/main/resources/db/migration/V4__show_seat_prices.sql) |
| `reservation` | `reservations`, `reservation_seats`, `reservation_requests` | [V5](../../backend/src/main/resources/db/migration/V5__reservations.sql), [V6](../../backend/src/main/resources/db/migration/V6__reservation_lifecycle.sql), [V7](../../backend/src/main/resources/db/migration/V7__reservation_idempotency.sql) |
| `booking` | `bookings`, `booking_requests` | [V8__booking.sql](../../backend/src/main/resources/db/migration/V8__booking.sql) |

---

## 3. Luồng Giữ ghế → Tạo Booking (End-to-End)

```mermaid
sequenceDiagram
    actor User as Khách hàng (Tab React)
    participant UI as HoldPanel + useHold
    participant ResCtrl as ReservationRequestController
    participant ResReq as ReservationRequestService
    participant ResSvc as ReservationService
    participant BookCtrl as BookingController
    participant BookSvc as BookingService
    participant DB as PostgreSQL

    Note over UI: Kiểm tra Web Lock theo tabId trong sessionStorage
    User->>UI: Chọn tối đa 6 ghế và bấm "Giữ ghế đã chọn"
    UI->>ResCtrl: POST /api/v1/reservations (CSRF + holdKey)
    ResCtrl->>ResReq: create(ownerId, holdKey, showId, seatIds)
    ResReq->>ResReq: requireReady() + hash key + fingerprint
    ResReq->>DB: pg_try_advisory_xact_lock + check reservation_requests
    alt Có request cùng key đang chạy
        ResReq-->>UI: 202 PENDING (Retry-After: 1)
    else Key mới
        ResReq->>ResSvc: holdInTransaction(showId, ownerId, sortedSeatIds)
        ResSvc->>DB: Lock shows FOR UPDATE -> Lock show_seats ORDER BY id FOR UPDATE
        ResSvc->>DB: INSERT reservations + reservation_seats, UPDATE show_seats = HELD
        ResReq->>DB: INSERT reservation_requests + COMMIT
        ResReq-->>UI: 201 Created (reservationId, expiresAt, giá thực tế)
    end

    Note over UI: Hiển thị countdown và giá thực tế từ server
    User->>UI: Bấm "Tạo booking"
    UI->>BookCtrl: POST /api/v1/bookings (CSRF + bookingKey mới)
    BookCtrl->>BookSvc: create(ownerId, bookingKey, reservationId)
    BookSvc->>DB: Lock advisory + check booking_requests
    BookSvc->>DB: Qua ReservationBookingAccess khóa show -> reservation
    BookSvc->>DB: Kiểm tra HELD & chưa quá hạn -> INSERT bookings + booking_requests
    BookSvc-->>UI: 201 Created (bookingId, status = PENDING)
```

---

## 4. Vòng đời Trạng thái Chính

```mermaid
stateDiagram-v2
    direction LR
    [*] --> AVAILABLE: Admin import & set giá (V3, V4)
    AVAILABLE --> HELD: Giữ ghế thành công (ADV-009)
    HELD --> AVAILABLE: Khách hủy hoặc quá hạn 10 phút (ADV-010, ADV-015)
    HELD --> SOLD: Confirm sau thanh toán (Sprint 9 ADV-034)
```

| Tài nguyên | Trạng thái DB | Trạng thái trả ra API | Ghi chú |
|---|---|---|---|
| **Show** | `DRAFT` → `PUBLISHED` → `CANCELLED` | Giống DB | Mở bán (`sales_opened_at`) là khóa sơ đồ & giá vĩnh viễn. |
| **ShowSeat** | `AVAILABLE` ↔ `HELD` → `SOLD` | Giống DB | Tạo booking M1 **không** chuyển sang `SOLD`, ghế vẫn là `HELD`. |
| **Reservation** | `HELD`, `RELEASED`, `EXPIRED`, `CONFIRMED` | `RELEASED` đổi tên thành `CANCELLED` | Replay qua `Idempotency-Key` luôn trả snapshot `HELD` lúc tạo. |
| **Booking** | Chỉ lưu bản ghi gắn `reservation_id` | `PENDING`, `CANCELLED`, `EXPIRED` | Tính động theo trạng thái `Reservation` + đồng hồ server `Clock`. |

---

## 5. Bảng "Bắt bệnh nhanh": Lỗi ở đâu → Mở file nào?

| Triệu chứng / Nhóm lỗi | Mở file này để kiểm tra |
|---|---|
| **Lỗi `401`, `403`, CSRF, login session Redis, JWT** | [SecurityConfig.java](../../backend/src/main/java/com/ticketlock/SecurityConfig.java), [JwtSecurityConfig.java](../../backend/src/main/java/com/ticketlock/security/jwt/JwtSecurityConfig.java), [LoginController.java](../../backend/src/main/java/com/ticketlock/auth/controller/LoginController.java) |
| **Lỗi format JSON lỗi (`400`/`404`/`409`/`503`) hoặc thiếu `traceId`** | [ApiExceptionHandler.java](../../backend/src/main/java/com/ticketlock/api/ApiExceptionHandler.java), [ApiTraceFilter.java](../../backend/src/main/java/com/ticketlock/security/ApiTraceFilter.java) |
| **Lỗi Flyway migration / sai schema / `ddl-auto=validate`** | [db/migration/](../../backend/src/main/resources/db/migration/), [application.properties](../../backend/src/main/resources/application.properties) |
| **Lỗi tạo/publish Show, khóa layout, giá vé, snapshot** | [EventController.java](../../backend/src/main/java/com/ticketlock/event/controller/EventController.java), [EventService.java](../../backend/src/main/java/com/ticketlock/event/service/EventService.java), [SeatLayoutService.java](../../backend/src/main/java/com/ticketlock/event/service/SeatLayoutService.java), [EventQueryService.java](../../backend/src/main/java/com/ticketlock/event/service/EventQueryService.java) |
| **Lỗi giữ ghế, kẹt khóa, sai giá snapshot** | [ReservationService.java](../../backend/src/main/java/com/ticketlock/reservation/service/ReservationService.java), [ReservationWriteRepository.java](../../backend/src/main/java/com/ticketlock/reservation/repository/ReservationWriteRepository.java) |
| **Lỗi retry `Idempotency-Key`, `202 PENDING`, `409 REUSED`** | [ReservationRequestService.java](../../backend/src/main/java/com/ticketlock/reservation/service/ReservationRequestService.java), [BookingService.java](../../backend/src/main/java/com/ticketlock/booking/service/BookingService.java) |
| **Lỗi hủy hold, sai `version`, hết hạn không tự dọn** | [OwnedReservationService.java](../../backend/src/main/java/com/ticketlock/reservation/service/OwnedReservationService.java), [ReservationLifecycleService.java](../../backend/src/main/java/com/ticketlock/reservation/service/ReservationLifecycleService.java) |
| **Lỗi `503 RECOVERY_IN_PROGRESS` lúc khởi động** | [ReservationRecoveryRunner.java](../../backend/src/main/java/com/ticketlock/reservation/service/ReservationRecoveryRunner.java), [ReservationRecoveryState.java](../../backend/src/main/java/com/ticketlock/reservation/service/ReservationRecoveryState.java) |
| **Lỗi UI đếm ngược, Duplicate Tab, mất mạng retry** | [useHold.ts](../../frontend/src/features/booking/useHold.ts), [HoldPanel.tsx](../../frontend/src/features/booking/HoldPanel.tsx), [BookingsPage.tsx](../../frontend/src/features/booking/BookingsPage.tsx) |
| **Lỗi reverse proxy, Security Headers, HTTPS tunnel** | [nginx.conf](../../frontend/nginx.conf), [compose.demo.yaml](../../compose.demo.yaml) |
