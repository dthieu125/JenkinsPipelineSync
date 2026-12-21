# Roadmap còn lại — Pipeline Script Sync

Phase A (onboarding + an toàn) đã được triển khai trong bản 2.0.0. Các hạng mục dưới đây chưa làm, ghi lại để xử lý ở bản sau.

## Phase A — việc còn lại trước khi release

- Chạy Task 29 trong `docs/superpowers/plans/2026-12-17-pipeline-script-sync-2.0.0.md`: 16 kiểm tra thủ công trên Windows PowerShell 5.1 với Jenkins dev chạy bằng `mvn hpi:run`. Gồm enrollment wizard, code dùng một lần/hết hạn, backup config, URL sai, map thư mục đệ quy, lần chạy đầu (seed/report/skip), `-InitialPull`, revoke, config legacy Basic, token không portable sang máy/user khác, rename/delete, dashboard.
- Cân nhắc đổi ngày CHANGELOG 2.0.0 từ `2026-12-17` thành ngày release thực tế.
- Đánh giá lại cảnh báo Maven có sẵn: `java-diff-utils` được bundle nhưng chưa khai báo trong `hpi.bundledArtifacts`.
- Có thể bổ sung test harness PowerShell (Pester) nếu muốn tự động hóa watcher/setup; hiện các phần này chỉ được kiểm tra bằng script tạm và kiểm tra thủ công.
- Device token hiện áp dụng cho toàn bộ pipeline job; nếu cần giới hạn theo job/folder thì làm ở Phase C hoặc một spec riêng.

## Phase B — quản lý và bảo vệ script inline

Ưu tiên cao nhất của bản kế tiếp:

1. **Export/import toàn bộ job inline**
   - Bootstrap đưa toàn bộ Pipeline script inline trên Jenkins ra folder local (hoặc repo Git) mà không cần điền `JobMap`.
   - Import/khôi phục từ folder trở lại Jenkins, giữ nguyên quy tắc sandbox hiện có.
   - Có chế độ dry-run và báo cáo job nào sẽ tạo/không hỗ trợ.

2. **Validate script trước khi push**
   - Gọi `/pipeline-model-converter/validate` (hoặc cơ chế tương đương) trước khi apply pending change / direct push.
   - Chặn script lỗi cú pháp, trả diff/lỗi rõ ràng cho admin.
   - Chỉ áp dụng cho Pipeline job inline; không tạo job mới ngoài ý muốn.

3. **Lịch sử version và rollback**
   - Lưu snapshot script theo từng lần apply/report (không chỉ pending change hiện tại).
   - Dashboard xem lịch sử từng job, diff giữa các version, rollback một click có xác nhận.
   - Cửa sổ lưu trữ/giới hạn dung lượng cấu hình được.

4. **Gia cố nền tảng cho B**
   - Thêm test hồi quy cho các luồng lưu state lỗi/rollback nếu cần.
   - Chống sửa attribution chéo actor đã có từ 2.0.0; giữ nguyên nguyên tắc này khi thêm history.

## Phase C — mở rộng workflow và nền tảng

1. **CLI đa nền tảng / VS Code extension**
   - Thay hoặc bổ sung watcher PowerShell để chạy được trên macOS/Linux.
   - Lệnh `scriptsync pull/push/diff` dùng được trong terminal và CI/pre-commit.
   - Có thể làm VS Code extension để xem diff và conflict ngay trong editor, không cần `code --diff`.

2. **Review qua Git/PR**
   - Watcher commit thay đổi lên branch; plugin/dashboard hiển thị trạng thái gắn với commit/PR.
   - Dùng review flow hiện có của team; merge/PR approve mới push vào Jenkins.
   - Giữ dashboard nội bộ cho team không dùng Git.

3. **Phân quyền theo job và nhiều người dùng**
   - Thay quyền `ADMINISTER` chung bằng quyền scoped theo job/folder cho report/push, giảm rủi ro admin token/device token.
   - Scope device token theo job/folder, có giao diện quản lý cấp quyền.

4. **3-way merge trên web**
   - Xử lý conflict trực tiếp trong dashboard thay vì chỉ mở VS Code.
   - Hiển thị base/local/remote và cho chọn từng phần.

5. **Snapshot định kỳ và phát hiện sửa ngoài quy trình**
   - Snapshot script theo lịch, diff giữa các lần build/snapshot.
   - Cảnh báo khi script bị đổi trực tiếp trên Jenkins UI ngoài luồng report/push.

6. **Tích hợp CI**
   - CLI kiểm tra drift, validate script, export/restore trong pipeline CI/CD.
   - Hỗ trợ nhiều watcher/agent nhưng vẫn có khóa theo folder/state để tránh ghi đè.

## Thứ tự đề xuất

1. Hoàn tất kiểm tra thủ công Phase A và phát hành 2.0.0.
2. Làm Phase B (export/import, validate, history + rollback) thành một spec/version riêng.
3. Làm Phase C theo từng phần nhỏ: CLI/VS Code trước, rồi Git/PR, rồi phân quyền scoped và conflict web.
