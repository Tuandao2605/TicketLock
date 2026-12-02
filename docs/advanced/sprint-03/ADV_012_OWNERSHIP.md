# ADV-012 — Ownership và kiểm thử tranh chấp

**Trạng thái:** DONE — đã triển khai, review và kiểm thử ngày 01/12/2026 theo yêu cầu người dùng. ADV-010 và ADV-011 được đóng sau đó theo yêu cầu người dùng.

- `GET /api/v1/reservations/{id}` trả trạng thái hiện tại, version, deadline và snapshot giá; `DELETE` yêu cầu session CUSTOMER, CSRF và header `X-Reservation-Version` lấy từ GET. Owner lấy từ principal trong service, không lấy từ client. User khác và ADMIN trả 403; ID không tồn tại trả 404.
- Hủy kiểm tra owner sau khi khóa show và reservation; chỉ chuyển reservation HELD đúng version trong cùng transaction với ghế và snapshot version. Version cũ hoặc trạng thái không cho hủy trả 409. Hủy lại reservation RELEASED trả 204, không tác động hold mới. API trả trạng thái RELEASED dưới tên CANCELLED.
- Test service và MockMvc kiểm tra owner, ADMIN, CSRF, version, hủy lặp và hold thay thế. Test PostgreSQL chạy 8 request tranh một ghế và 2 nhóm giao nhau, kiểm tra một reservation thắng, không giữ một phần và version ghế/show đúng. Toàn bộ 28 test reservation, migration và API sự kiện đã qua.
- V7 trong commit trước có cú pháp `UUID FOREIGN KEY REFERENCES` không hợp lệ với PostgreSQL; đã sửa thành column constraint `UUID REFERENCES` để migration cài mới chạy được. Nếu một môi trường đã áp dụng bản V7 khác trước khi cú pháp sai được commit, phải đối chiếu Flyway checksum và migration history của môi trường đó; không tự chạy repair, baseline hay xóa dữ liệu.
