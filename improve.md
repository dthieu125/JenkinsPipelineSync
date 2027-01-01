# Pipeline Script Sync 2.3.0 — cải thiện và kiểm thử

Review ban đầu trên 2.2.0 (`688eae7`). Các ô đã đánh dấu ghi nhận phần triển khai. Checklist cuối trang dành cho lần thử trên Jenkins dev.

## P0 · Bảo vệ thay đổi

- [x] **01. Watch lần đầu** — [CLI](cli/scriptsync.js) báo `conflict` với lý do `no-baseline` khi hai bản khác nhau và chưa có mốc. Không tự push hoặc thay file. Nếu file chưa tồn tại, Watch tải về. Nếu hai bản giống nhau, Watch ghi nhận mốc.
- [x] **02. Pull** — Đọc lại file sau khi nhận phản hồi. File đã sửa được giữ nguyên, job sạch vẫn cập nhật. Chỉ dùng `pull --job <job> --force` sau khi sao lưu. [VS Code](vscode-extension/extension.js) chặn Pull nếu tài liệu có thay đổi chưa lưu.
- [x] **03. Tải bản so sánh** — `pull --out <file>` yêu cầu một job và không thay đổi mốc đồng bộ của file chính.

## P1 · Thao tác hằng ngày

- [x] **04. Dashboard** — [Danh sách duyệt](pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/index.jelly) ở đầu trang, hiển thị số Pending và Stale. Lọc theo tên job hoặc thư mục, giữ bộ lọc khi đổi trạng thái và quay về từ View diff.
- [x] **05. VS Code** — Ưu tiên job đã cấu hình, sau đó gợi ý file đang mở theo đường dẫn đầy đủ. Hủy chọn không báo lỗi. Xung đột có nút Diff Preview. Lỗi kiểm tra script hiển thị dòng và cột nếu có.
- [x] **06. CI** — `watch --cycles N` giữ mã lỗi qua các vòng. Lỗi trả 1, xung đột trả 2, thành công trả 0. Lỗi được ưu tiên khi có cả hai.

## P2 · Hiệu năng

- [x] **07. Watch** — [API Pull](pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java) nhận `ifHash`. Nếu trùng, API chỉ trả hash và `unchanged`. Nếu khác, API trả cả nội dung và hash trong cùng phản hồi. Client cũ vẫn dùng được.
- [x] **08. Dashboard** — Lưu danh sách thay đổi, thiết bị, lịch sử và cảnh báo trong biến Jelly của lượt hiển thị. [SyncDashboard](pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java) dùng chung danh sách thay đổi để đếm và lọc.

Đo bằng máy chủ giả lập trên localhost với 100 job, mỗi script 4 KiB và 10 vòng không đổi. Cả hai lần dùng 1.000 request. Tổng nội dung JSON phản hồi giảm từ 4.257.900 xuống 98.000 byte, chưa tính header và URL. Thời gian lần lượt 981 ms và 926 ms. Khi đổi một job, vòng tiếp theo tải đúng nội dung mới. Cần đo lại trên Jenkins thật trước khi kết luận về độ trễ.

## Kiểm tra trên máy dev

- [ ] Cài [HPI 2.3.0](dist/pipeline-script-sync-2.3.0.hpi). Mở **Manage Jenkins → Script Sync**, kiểm tra enrollment khi chưa có thiết bị, bộ lọc khi có nhiều job và khi không có kết quả.
- [ ] Trên job thử, sửa hai phía rồi mở **View diff → Back to list**. Kiểm tra bộ lọc. Sau rollback, tải lại và kiểm tra phiên bản mới nhất.
- [ ] Dùng thư mục thử chưa có state, chuẩn bị file khác Jenkins. Chạy `node cli/scriptsync.js watch --once --dry-run`, kiểm tra `no-baseline`, sau đó xem `diff` trước khi chọn hướng đồng bộ.
- [ ] Trong VS Code, thử hai file trùng tên ở hai thư mục, tài liệu chưa lưu, hủy chọn job, preview xung đột và lỗi cú pháp.
- [ ] Kiểm tra tương thích watcher PowerShell theo [hướng dẫn](docs/USAGE.md). HPI không cập nhật CLI, extension hoặc PowerShell trên máy dev.
