# Báo cáo Kiểm thử Hệ thống TicketLock (Sprint 1 → Sprint 4)

**Cập nhật:** 11/12/2026
- **Backend (`./backend/gradlew -p backend test` trên `compose.test.yaml` — PostgreSQL 17 & Redis 7.4):** **77 / 77 tests PASS** (`0` fail, `0` error, `0` skipped) qua 17 test suites.
- **Frontend (`npm --prefix frontend test && npm --prefix frontend run build` trên `node --test` + `jsdom`):** **25 / 25 tests PASS**, `tsc --noEmit` và `vite build` thành công.

---

## Tổng quan theo từng loại kiểm thử

| Nhóm / Loại test | Phạm vi kiểm thử | Số suite / file | Tổng số test | Kết quả |
|---|---|---:|---:|---|
| **1. Giữ ghế, Tranh chấp (Race), Idempotency, Booking & Recovery** | PostgreSQL thật + `MockMvc` | 1 suite | **32** | **32 PASS** |
| **2. Event, Show, Layout ghế & Inventory** | JPA / PostgreSQL thật + `MockMvc` | 4 suites | **16** | **16 PASS** |
| **3. Migration Database (Flyway)** | PostgreSQL thật (multi-schema) | 1 suite | **3** | **3 PASS** |
| **4. Xác thực, Session Redis & JWT** | `MockMvc` + Redis thật + PostgreSQL | 5 suites | **11** | **11 PASS** |
| **5. Phân quyền, Method Security & Ownership Hồ sơ** | `MockMvc` + Method Security | 4 suites | **13** | **13 PASS** |
| **6. Khởi động Context & Định danh User UUIDv7** | Spring Boot + PostgreSQL | 2 suites | **2** | **2 PASS** |
| **7. Frontend UI, Đa tab (Web Locks) & Auth Form** | React 19 + `jsdom` + Mock API | 3 files | **25** | **25 PASS** |
| **Tổng cộng** | | **20** | **102** | **102 PASS** |

---

## 1. Test Giữ ghế, Tranh chấp (Race), Idempotency, Booking & Recovery

- **File:** [ReservationIntegrationTests.java](../../../backend/src/test/java/com/ticketlock/reservation/ReservationIntegrationTests.java) · **Thời gian chạy:** `4.237s` · **Kết quả:** **32 / 32 PASS**

### 1.1. Giữ nhóm ghế nguyên tử & All-or-nothing (ADV-009)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `holdsAtomicallyAndPreservesPriceSnapshot` | Giữ nhóm ghế, kiểm tra deadline 10 phút, lưu đúng `owner_id`/`show_id`, tăng `seat_map_version` và chứng minh đổi giá `show_seats` sau hold không làm đổi snapshot giá trong `reservation_seats`. | PASS | 0.084s |
| `holdsSixSeatsInOneGroup` | Giữ tối đa 6 ghế trong cùng 1 transaction thành công. | PASS | 0.067s |
| `rejectsInvalidGroupWithoutPartialHold` | Từ chối nhóm ghế sai/không hợp lệ và đảm bảo không tạo hold một phần. | PASS | 0.081s |
| `rejectsSeatFromAnotherShow` | Chặn giữ ghế không thuộc `showId` truyền vào. | PASS | 0.123s |
| `failureAfterSeatWritesRollsBackEntireHold` | Giả lập lỗi sau bước ghi ghế → kiểm tra rollback toàn bộ. | PASS | 0.063s |
| `commitFailureDoesNotReturnSuccess` | Chứng minh lỗi lúc commit không trả thành công cho caller. | PASS | 0.051s |

### 1.2. Vòng đời Hold, Deadline & Chống Stale Command (ADV-010)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `deadlineIsCheckedWithoutWaitingForWorker` | Chứng minh `confirm` sau hạn bị từ chối theo đồng hồ server ngay cả khi worker hết hạn chưa chạy. | PASS | 0.055s |
| `staleCommandsCannotTouchNewHold` | Lệnh `release`/`expire` mang `version` cũ không thể chạm vào hold mới của người khác. | PASS | 0.058s |
| `expiredHoldCannotReleaseItsReplacement` | Hold đã hết hạn không thể nhả ghế của hold mới thay thế. | PASS | 0.086s |
| `lifecycleWriteFailureRollsBackAllChanges` | Lỗi khi chuyển trạng thái vòng đời rollback sạch cả ghế và reservation. | PASS | 0.056s |
| `confirmBeforeDeadlineIsAtomicAndRepeatIsStale` | `confirm` trước hạn chuyển ghế sang `SOLD`; gọi lặp lại trả `STALE`. | PASS | 0.051s |
| `workerIsRepeatableAndRechecksDeadline` | Worker `expireDue` chạy lặp an toàn và kiểm tra lại hạn dưới lock. | PASS | 0.067s |

### 1.3. Idempotency & Tra cứu kết quả (ADV-011)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `idempotentReplayAndLookupPersistOriginalResult` | Retry cùng `Idempotency-Key` (kể cả đảo thứ tự ghế) trả nguyên reservation cũ; khác user tra cứu trả `404`; cùng key đổi ghế trả `409 IDEMPOTENCY_KEY_REUSED`. | PASS | 0.722s |
| `idempotencyKeepsFinalBusinessFailure` | Lỗi nghiệp vụ cuối (`409` hết ghế) được lưu lại và trả đúng lỗi đó khi retry cùng key, kể cả sau khi ghế đó được nhả ra. | PASS | 0.083s |
| `idempotencyRollsBackWithCommitFailure` | Lỗi ở bước commit bảng idempotency rollback cả hold và không lưu record rác. | PASS | 0.056s |
| `reservationEndpointsEnforceCustomerCsrfOwnerAndStrictBody` | Kiểm tra `POST /reservations` & `GET /reservation-requests` qua `MockMvc`: bắt buộc `CUSTOMER`, CSRF, body chặt (chặn `ownerId` giả), cách ly theo owner. | PASS | 0.127s |

### 1.4. Ownership & Hủy Hold (ADV-012)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `ownedEndpointsEnforceOwnershipCsrfAndVersion` | Kiểm tra `GET`/`DELETE /api/v1/reservations/{id}`: chặn user khác và `ADMIN` (`403`), bắt buộc CSRF và `X-Reservation-Version`, hủy lặp trả `204` không đụng hold mới. | PASS | 0.612s |
| `ownershipIsEnforcedInServiceEvenWithoutController` | Kiểm tra gọi thẳng `OwnedReservationService` vẫn chặn `AccessDeniedException` khi sai chủ. | PASS | 0.066s |

### 1.5. Bộ test Tranh chấp Đồng thời — Race Condition Tests (ADV-010, 011, 012, 013)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `manyRequestsForOneSeatProduceOneHold` | 8 luồng bắn đồng thời tranh cùng 1 ghế → chỉ đúng 1 hold thắng, 1 ghế `HELD`, `seat_map_version` tăng 1. | PASS | 0.083s |
| `overlappingGroupsHaveOneWinnerAndNoPartialHold` | 2 luồng giữ 2 nhóm ghế giao nhau (`[A1,A2]` và `[A2,A3]`) → chỉ 1 bên thắng, không giữ nửa vời, tổng `version` ghế khớp. | PASS | 0.081s |
| `concurrentHoldsHaveOneWinner` | 2 luồng cạnh tranh đồng thời cùng 1 ghế ở tầng service → chỉ 1 winner. | PASS | 0.073s |
| `confirmAndExpireRaceHasOneWinner` | Cuộc đua song song giữa `confirm` và `expire` → chỉ 1 lệnh chuyển trạng thái thành công. | PASS | 0.087s |
| `concurrentSameKeyReportsPendingThenReplaysCommittedResult` | 2 request cùng `Idempotency-Key` chạy song song → request thứ hai nhận `202 PENDING`, sau khi commit xong cả lookup và retry trả lại đúng kết quả. | PASS | 0.082s |
| `bookingDeadlineAndConcurrentDifferentKeys` | 2 luồng tạo booking từ 1 hold bằng 2 key khác nhau → 1 bên `201`, bên còn lại `409`; khi tới hạn `BookingService.get` trả `EXPIRED` dù reservation DB chưa được worker dọn. | PASS | 0.055s |

### 1.6. Booking & Hợp đồng HTTP (ADV-013)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `bookingIdempotencyOwnershipAndLifecycle` | Kiểm tra idempotency tạo booking (`BOOKING_EXISTS`, `IDEMPOTENCY_KEY_REUSED`, replay), ownership (`other` & `ADMIN` → `403`), logout không xóa booking, trạng thái `CANCELLED` khi hold bị hủy trong khi replay vẫn giữ `PENDING`. | PASS | 0.152s |
| `bookingHttpChecksCsrfInputAndOwner` | Kiểm tra `POST /bookings`, `GET /booking-requests`, `GET /bookings` qua `MockMvc`: CSRF, từ chối trường lạ (`total`), chặn sai chủ, giữ booking sau `POST /api/auth/logout`. | PASS | 0.170s |
| `cannotCreateBookingAtDeadline` | Chặn tạo booking đúng thời điểm/sau `expires_at` (`RESERVATION_UNAVAILABLE`). | PASS | 0.067s |
| `reservationAndBookingHttpEndpointsReturn202ConflictAndPagination` | Kiểm tra qua HTTP `MockMvc`: `409 SEAT_UNAVAILABLE`, `409 IDEMPOTENCY_KEY_REUSED`, `202 PENDING` + `Retry-After: 1`, `404` & `409 BOOKING_EXISTS`, phân trang `GET /bookings` (`page`, `size`) và lỗi `400` khi `page=-1`/`size=101`. | PASS | 0.415s |

### 1.7. Recovery từ PostgreSQL & Kiểm thử Crash (ADV-015)
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `recoveryReadsCommittedHoldsAndExpiresDueRowsBeforeOpeningCommands` | Hold quá hạn trong lúc tắt app được dọn sang `EXPIRED`/`AVAILABLE` khi chạy `recover()`; trong lúc recovery lệnh ghi bị chặn `RecoveryInProgressException`, sau đó mở lại bình thường. | PASS | 0.054s |
| `recoveryBlocksWriteApisWithHttp503AndProcessesMultipleBatches` | Kiểm tra qua `MockMvc` trả `HTTP 503 RECOVERY_IN_PROGRESS` (kèm `traceId`) cho mọi API ghi trong lúc recovery nhưng vẫn cho `GET`; chứng minh recovery fail giữ `ready = false`; và dọn sạch > 1 batch (`batchSize = 2`, 3 hold quá hạn + 1 hold còn hạn). | PASS | 0.222s |
| `commitFailureRollsBackAndLostResponseAfterCommitReplaysSameHold` | Dùng PostgreSQL constraint trigger giả lập lỗi trước commit khi tạo hold (rollback sạch `reservations`, `reservation_requests`, ghế `AVAILABLE`) và giả lập crash sau commit trước khi trả HTTP (retry cùng key lấy lại đúng hold). | PASS | 0.092s |
| `bookingCommitFailureRollsBackAndLostResponseAfterCommitReplaysSameBooking` | Tương tự cho `BookingService`: lỗi DB trước commit rollback sạch `bookings` + `booking_requests`; mất response sau commit khi retry cùng key trả lại đúng `bookingId` cũ. | PASS | 0.066s |

---

## 2. Test Event, Show, Layout ghế & Inventory (ADV-005, 006, 007)

**Tổng:** **16 / 16 PASS** qua 4 suites.

### 2.1. `EventApiTests` ([EventApiTests.java](../../../backend/src/test/java/com/ticketlock/event/controller/EventApiTests.java)) — `1.341s`
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `adminCreatesAndPublishesPricedLayoutThenPublicCanRead` | Luồng chuẩn: Admin tạo Event/Show → chưa publish thì public nhận `404` → import ghế chưa đặt giá bị chặn publish `409` → đặt giá & publish `200` → public đọc snapshot có `X-Trace-Id` và không lộ `ownerId` → sau khi mở bán không thể import ghế hay đổi giá (`409`). | PASS | 0.571s |
| `authorizationAndValidationAreEnforced` | Chặn chưa đăng nhập (`401`), `CUSTOMER` (`403`), thiếu CSRF (`403`), `page=-1` (`400`), UUID sai format (`400`). | PASS | 0.044s |
| `draftShowsAndInvalidPricingAreRejectedAndLateSeatImportRequiresRepricing` | Chặn public đọc ghế/show của show `DRAFT` (`404`), chặn giá âm/sai currency (`400`), và chặn publish (`409`) nếu import thêm ghế mới khi chưa đặt lại giá cho ghế mới. | PASS | 0.722s |

### 2.2. `SeatLayoutIntegrationTests` ([SeatLayoutIntegrationTests.java](../../../backend/src/test/java/com/ticketlock/inventory/SeatLayoutIntegrationTests.java)) — `0.294s`
| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `reusesSeatsAcrossShowsButKeepsStateSeparateAndImportIdempotent` | Hai show cùng event dùng chung `Seat` nhưng `ShowSeat` và trạng thái độc lập; import lặp không tạo trùng. | PASS | 0.075s |
| `rejectsDuplicateLabelsWithoutCreatingSeats` | Từ chối danh sách nhãn ghế trùng mà không ghi bản ghi nào. | PASS | 0.014s |
| `databaseRejectsDuplicateShowSeat` | Ràng buộc DB chặn `(show_id, seat_id)` trùng lặp. | PASS | 0.029s |
| `databaseRejectsSeatFromAnotherEvent` | FK tổng hợp DB chặn gắn ghế của event khác vào show. | PASS | 0.049s |
| `failedInventoryWriteRollsBackNewSeatDefinitions` | Lỗi ghi ở `Inventory` rollback luôn các `Seat` mới tạo ở `Event`. | PASS | 0.037s |
| `publishAndImportRaceUsesSameShowLock` | Race test giữa `publishShow` và `importSeats` trên PostgreSQL: dùng chung khóa `Show`, kết thúc nhất quán. | PASS | 0.081s |

### 2.3. `EventSchemaTests` ([EventSchemaTests.java](../../../backend/src/test/java/com/ticketlock/event/EventSchemaTests.java)) & `EventServiceTests` ([EventServiceTests.java](../../../backend/src/test/java/com/ticketlock/event/service/EventServiceTests.java)) — `0.096s`
| Suite & Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `EventSchemaTests.createsEventAndShowInPostgresWithUtcInstant` | Lưu/đọc `Event` & `Show` với `Instant` UTC trên PostgreSQL. | PASS | 0.017s |
| `EventSchemaTests.configuredLayoutPolicyRefusesPublishingUntilImplemented` | Chính sách layout chặn publish khi show chưa có ghế/giá. | PASS | 0.041s |
| `EventSchemaTests.databaseRejectsShowWithoutEvent` | FK DB chặn tạo `Show` không có `Event`. | PASS | 0.011s |
| `EventSchemaTests.databaseRejectsPublishedShowWithoutLockTimestamp` | Check constraint DB chặn `PUBLISHED` thiếu `sales_opened_at`. | PASS | 0.012s |
| `EventServiceTests.validatesRequiredFieldsAndFutureTime` | Kiểm tra tên/địa điểm rỗng và thời gian show phải ở tương lai. | PASS | 0.003s |
| `EventServiceTests.publishFailsClosedThenLocksEvenWhenCancelled` | Chặn publish khi layout chưa sẵn sàng; sau publish thì `sales_opened_at` giữ nguyên kể cả khi hủy show. | PASS | 0.004s |
| `EventServiceTests.refusesToPublishIfShowTimeHasPassed` | Từ chối publish show đã quá giờ diễn. | PASS | 0.002s |

---

## 3. Test Migration Database (Flyway — ADV-002, ADV-004)

- **File:** [MigrationIntegrationTests.java](../../../backend/src/test/java/com/ticketlock/migration/MigrationIntegrationTests.java) · **Thời gian chạy:** `1.028s` · **Kết quả:** **3 / 3 PASS**

| Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `freshMigrationCanRunTwice` | Chạy đủ 8 migration (`V1` → `V8`) trên schema sạch, chạy lại lần hai thực thi `0` migration (idempotent). | PASS | 0.449s |
| `baselinePreservesLegacyUserAndRefreshToken` | Dựng schema V1 + dữ liệu giả cũ, baseline V1 rồi migrate tiếp 7 bản (`V2` → `V8`), kiểm tra user & refresh token cũ còn nguyên vẹn. | PASS | 0.372s |
| `malformedMigrationFails` | Cố tình dùng file SQL sai cú pháp và kiểm chứng Flyway ném `FlywayException` (bắt được lỗi migration hỏng). | PASS | 0.205s |

---

## 4. Test Xác thực, Session Redis & JWT (Mini)

**Tổng:** **11 / 11 PASS** qua 5 suites.

| Suite & Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `RegistrationServiceTests.createsCustomerWithNormalizedEmailAndHashedPassword` | Chuẩn hóa email chữ thường/cắt khoảng trắng, hash BCrypt, gán cố định role `CUSTOMER`. | PASS | 0.172s |
| `RegistrationServiceTests.rejectsExistingEmail` | Chặn đăng ký trùng email. | PASS | 0.064s |
| `RegistrationServiceTests.rejectsPasswordExceedingBcryptByteLimit` | Chặn mật khẩu vượt quá giới hạn 72 bytes của BCrypt. | PASS | 0.003s |
| `JsonLoginTests.rotatesSessionPersistsAuthenticationAndLogsOut` | Đổi Session ID khi login (chống Session Fixation), lưu phiên, và xóa phiên khi logout. | PASS | 0.177s |
| `JsonLoginTests.rejectsMissingCsrfInvalidJsonAndBadCredentials` | Chặn login thiếu CSRF, sai JSON, hoặc sai mật khẩu (`401`). | PASS | 0.079s |
| `ConcurrentSessionTests.secondLoginExpiresFirstSessionButNotAnotherAccount` | Đăng nhập lần 2 cùng tài khoản làm hết hạn phiên cũ (`401`), không ảnh hưởng tài khoản khác. | PASS | 0.514s |
| `RedisSessionTests.sharesSessionAcrossInstancesSurvivesRestartAndEnforcesConcurrency` | Hai instance dùng chung Redis chia sẻ session, sống sót sau khi khởi động lại context, và thực thi giới hạn phiên đồng thời. | PASS | 2.958s |
| `JwtAccessTokenTests.loginIssuesTokenAndBearerWorksWithoutCreatingHttpSession` | Đăng nhập profile `jwt` cấp token, gọi API stateless bằng Bearer không tạo HTTP session. | PASS | 0.247s |
| `JwtAccessTokenTests.sessionLoginCannotAuthenticateStatelessApi` | Không cho dùng session cookie để gọi API stateless Bearer JWT. | PASS | 0.164s |
| `JwtAccessTokenTests.rejectsInvalidClaimsAndChangedPayloadAndAllowsAdminRole` | Chặn JWT sai claim/payload bị sửa và cho phép role `ADMIN` vào endpoint admin stateless. | PASS | 0.027s |
| `JwtAccessTokenTests.rejectsBadPasswordAndMalformedInput` | Từ chối sai mật khẩu và input JWT login không hợp lệ. | PASS | 0.195s |

---

## 5. Test Phân quyền, Method Security, Ownership & Khởi động (Mini + ADV-001)

**Tổng:** **15 / 15 PASS** qua 6 suites.

| Suite & Test case | Test để làm gì | Kết quả | Thời gian |
|---|---|---|---:|
| `CustomUserDetailsServiceTests` (3 tests) | Xác thực email + BCrypt, từ chối mật khẩu sai, email không tồn tại, và tài khoản bị khóa (`disabled`). | PASS | 0.412s |
| `MethodSecurityTests` (3 tests) | Chặn anonymous ở HTTP (`401`), chặn `CUSTOMER` cả khi gọi thẳng `@PreAuthorize` ở Service, cho phép `ADMIN`. | PASS | 0.095s |
| `RoleAuthorizationTests` (3 tests) | `CUSTOMER` gọi được `/api/v1/bookings` nhưng bị `403` ở `/api/v1/events`; `ADMIN` tạo được event nhưng bị `403` ở `/api/v1/bookings`; anonymous nhận `401`. | PASS | 0.143s |
| `UserOwnershipTests` (4 tests) | User chỉ xem được `/api/users/{id}` của chính mình, `ADMIN` không mặc nhiên xem được hồ sơ người khác, không lộ `passwordHash`, bảo vệ cả khi gọi Service trực tiếp. | PASS | 0.164s |
| `UserUuidTests.persistsAndFindsUserWithUuidVersionSeven` | Kiểm tra sinh khóa chính `UUIDv7` khi lưu `User` xuống PostgreSQL. | PASS | 0.014s |
| `TicketlockApplicationTests.contextLoads` | Kiểm tra toàn bộ Spring Boot context khởi động thành công với cấu hình CI. | PASS | 0.003s |

---

## 6. Test Frontend (React 19, TypeScript, jsdom — ADV-008 & ADV-014)

**Công cụ:** `node --test` + `jsdom` + Vite SSR module loader (`npm --prefix frontend test`) và `tsc --noEmit && vite build`.  
**Tổng:** **25 / 25 PASS** (`1.21s`), build thành công (`0` lỗi typecheck).

### 6.1. API Logic & Khám phá sự kiện (`bookingApi.test.js`, `eventExplorerLogic.test.js` — 4 tests)
- File: [bookingApi.test.js](../../../frontend/src/features/booking/bookingApi.test.js), [eventExplorerLogic.test.js](../../../frontend/src/features/events/eventExplorerLogic.test.js)

| Test case | Test để làm gì | Kết quả |
|---|---|---|
| `countdown uses deadline and server clock offset, never below zero` | Tính đếm ngược theo `expiresAt` + độ lệch đồng hồ server, không âm, format tiền tệ VND. | PASS |
| `booking API uses same-origin credentials and preserves pending state` | Gửi `credentials: 'same-origin'`, `Idempotency-Key`, giữ `Retry-After` khi `202 PENDING`. | PASS |
| `seat selection uses show-seat IDs and rejects unavailable seats` | Chọn ghế bằng `showSeatId`, chặn ghế `HELD`/`SOLD`, giới hạn tối đa 6 ghế. | PASS |
| `API requests use the session and handle 401, 403 and service errors` | Xử lý thông báo lỗi cho `401`, `403`, `503`. | PASS |

### 6.2. Giao diện, Đa tab (Web Locks), Recovery UI & Auth ([ui.test.js](../../../frontend/tests/ui.test.js) — 21 tests)
| Test case | Test để làm gì | Kết quả |
|---|---|---|
| Navigation & Pages (3 tests) | Liên kết điều hướng, `aria-current="page"`, sidebar sự kiện, phân biệt nội dung giữa `/`, `/events`, `/bookings`, `/profile` và `resolvePage`. | PASS |
| `event/show selection uses IDs and resets when switching shows` | Chọn event/show bằng ID, reset ghế khi đổi suất diễn. | PASS |
| `price filter keeps selected seats in the review panel and permits removing them` | Lọc theo giá vẫn giữ danh sách ghế đã chọn và cho bỏ chọn. | PASS |
| `a late response from the previous show cannot replace the current snapshot` | Response chậm của show cũ không ghi đè sơ đồ ghế của show mới. | PASS |
| `event explorer renders empty and forbidden states` | Hiển thị đúng trạng thái rỗng và lỗi phân quyền. | PASS |
| `account page handles guest and authenticated session` | Trang `/profile` xử lý cả trạng thái khách chưa đăng nhập và đã đăng nhập. | PASS |
| `booking page loads owned bookings and current detail from the server` | Trang `/bookings` tải danh sách và chi tiết booking từ server. | PASS |
| `hold survives unknown response and reload; retry uses the original key and payload` | Mất phản hồi + reload giữ nguyên key/payload cũ để retry an toàn. | PASS |
| `booking requires a separate click, and cancellation uses current reservation version` | Tạo booking cần bấm nút riêng sau khi giữ ghế; hủy gửi kèm `version` mới nhất và CSRF. | PASS |
| `independent tabs retain their own requests and do not create holds on reload` | Hai tab độc lập giữ state riêng trong `sessionStorage`, reload không tự gửi lại `POST`. | PASS |
| `price changes are highlighted before booking and expired holds cannot be silently discarded` | Cảnh báo khi giá thực tế thay đổi so với lúc chọn; hold hết hạn không tự hủy âm thầm. | PASS |
| `a duplicated tab with a live tab lock does not inherit the original hold` | Duplicate tab phát hiện Web Lock đang giữ bởi tab gốc và tự tách phiên độc lập. | PASS |
| `pending lookup 404 never creates a new reservation or changes the idempotency key` | Tra cứu `404` không tự sinh key mới hay giữ ghế mới. | PASS |
| `pending booking survives reload and retries the same reservation with the same key` | Trạng thái pending tạo booking sống sót qua reload và retry bằng đúng key cũ. | PASS |
| `old unconfirmed request is not retried beyond safe key retention` | Khóa nút retry khi quá 23 giờ (chỉ cho phép tra cứu). | PASS |
| `seat conflict refreshes the snapshot and allows a new selection` | Gặp `409` tự làm mới sơ đồ ghế và cho chọn lại. | PASS |
| `unsupported tab locking prevents unsafe hold creation` | Chặn tạo hold nếu trình duyệt thiếu `navigator.locks` (hoặc không ở HTTPS/localhost). | PASS |
| `login toggles password visibility, shows 401 error, and handles session logout` | Toggle hiện/ẩn mật khẩu, báo lỗi `401`, hiển thị session và đăng xuất có CSRF. | PASS |
| `registration enforces 72-byte UTF-8 password limit and displays server responses` | Chặn mật khẩu > 72 bytes UTF-8 tại client, hiển thị lỗi `409` và thành công `201`. | PASS |

---

## 7. Giới hạn hiện tại (Chưa kiểm thử trong phạm vi Sprint 1–4)

- **Frontend E2E trên trình duyệt thật:** 25 test frontend hiện chạy trên `jsdom` với mock `fetch`; chưa chạy kiểm thử tự động trên trình duyệt thật (Chromium/Firefox) kết nối end-to-end với Nginx + Backend thật.
- **Load test hiệu năng & Chaos/Kill process thật:** Thuộc phạm vi các ticket tiếp theo (**ADV-016** cho HTTP load test baseline M1, **ADV-028** & **ADV-044** cho chaos/kill process thật).
