# Bài thực hành quyền sở hữu dữ liệu

## Mục tiêu

Cùng role CUSTOMER không có nghĩa được xem hồ sơ của mọi customer.
UUID khó đoán không thay thế kiểm tra quyền sở hữu ở backend.

## Code

```text
user/controller/UserController → user/service/UserService
                                       |
                          ownerId được Controller truyền tường minh
                                       |
                              UserRepository → UserMapper → UserResponse
```

Đây là nội dung lab gốc. Trong code hiện hành, `UserController` lấy UUID từ
`Authentication` rồi gọi `UserService.profile(ownerId, userId)`. Service so sánh
hai UUID tường minh và không đọc `SecurityContextHolder`; password hash không có
trong DTO. `UserSecurity` và `@PreAuthorize` trên service đã được gỡ.

## Thử bằng Postman

1. Đăng ký hai tài khoản A và B; login từng tài khoản để lấy UUID qua GET `/api/users/me`.
2. Lưu UUID của cả hai, sau đó login A và giữ cookie phiên A.
3. GET `/api/users/{UUID-của-A}` phải trả 200.
4. Đổi thành UUID của B: phải trả 403 dù A và B đều là CUSTOMER.
5. UUID hợp lệ nhưng không tồn tại cũng trả 403; UUID sai định dạng trả 400.
6. Xóa cookie và thử lại: trả 401.

Ở bài này ADMIN cũng chỉ được đọc hồ sơ chính mình, chưa có chức năng quản trị
hồ sơ người khác. Nếu sau này thêm, phải thiết kế quyền riêng.

GET không cần CSRF token. Khi login/logout vẫn dùng CSRF và cookie như bài trước.

## Debug

Đặt breakpoint trong `UserController.profile()` và `UserService.profile()`.
Khi A yêu cầu hồ sơ B, Controller truyền owner ID của A và ID của B; service từ
chối trước khi đọc UserRepository. Khi A yêu cầu hồ sơ A, service đọc dữ liệu rồi
mapper tạo DTO.

## Tự trả lời

1. Vì sao hasRole('CUSTOMER') chưa đủ bảo vệ hồ sơ?
2. Vì sao không tin userId do client gửi hoặc chỉ so sánh hai giá trị client cung cấp?
3. Mapper có nhiệm vụ kiểm tra quyền không?
4. Vì sao API không trả JPA entity User trực tiếp?

Đây là nền tảng để kiểm tra ownership booking khi triển khai nghiệp vụ đặt vé.
Không sửa schema database cho bài này.
