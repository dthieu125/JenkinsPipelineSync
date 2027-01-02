# Pipeline Script Sync — kế hoạch cải tiến

## 4.1.0 — phản hồi sau khi dùng 4.0.0

- [x] Gói tải xuống dùng tên job. Setup và watcher dùng PowerShell, mỗi thư mục chỉ có sync.ps1.
- [x] Cải thiện giao diện quản trị, bộ lọc, thống kê và nút Apply script to this job.
- [x] Dựng lại diff của thay đổi đã áp dụng dựa trên phiên bản script còn trong lịch sử.
- [x] Mặc định Auto cho admin thiết lập mới. Chỉ tự ghi khi thay đổi riêng script và hash gốc còn khớp.
- [x] Hỗ trợ Linux bằng PowerShell 7, không lưu API token vào file trên Linux.
- [x] Cho phép admin chọn một Jenkins agent và chỉ xuất Jenkinsfile theo một chiều.
- [ ] Chạy thử trên Linux với pwsh và xem giao diện trên trình duyệt thật ở cả giao diện sáng và tối.

## 4.0.0

Mục tiêu: chọn Test_App trên Jenkins, tải gói, chọn S:\pipeline và chạy sync.bat. Giữ cấu trúc thư mục Jenkins. Mỗi liên kết gồm job, thiết bị và thư mục. Một job có thể có nhiều liên kết.

- [x] 3.1.0 — Pipeline Sync trên trang chính. Liệt kê job, thiết bị, thư mục, lần sync, heartbeat gộp 15s. Phân biệt Online / Unstable / Offline với Synced / Pending / Conflict / Error. Lọc và đếm riêng job, thiết bị, liên kết.
- [x] 3.2.0 — Pipeline Sync tại từng job, tải ZIP và setup.bat. Không nhúng token. Bảo vệ thông tin xác thực bằng DPAPI.
- [x] 3.3.0 — Windows client, sync.bat từng job, sync-all.bat từng cấp, status.bat, tránh chạy trùng và tự kết nối lại.
- [x] 3.4.0 — Jenkinsfile, config.yaml, parameters.yaml, export lần đầu và đồng bộ hai chiều. Giữ XML tùy biến và kiểm tra trước khi ghi.
- [x] 3.5.0 — Review mặc định, Auto Sync có quyền, Download Only, so sánh conflict và xử lý nhiều máy. Giới hạn theo quyền job, ẩn đường dẫn của người khác, ngắt liên kết.
- [x] 4.0.0 — Hoàn thiện trải nghiệm, kiểm thử, tài liệu và HPI.

### Kết quả và giới hạn 4.0.0

- [x] JenkinsRule chạy Jenkins thử nghiệm, tải ZIP và thực thi PowerShell trên Windows qua HTTP. Đã kiểm tra export, heartbeat, preview, apply tham số VERSION và từ chối bản xem trước cũ.
- [x] Kiểm tra quyền Read, Configure và Admin, ẩn đường dẫn riêng tư, duyệt script và ngắt liên kết.
- [x] ClientSmoke.ps1 kiểm tra cấu trúc thư mục, khóa dữ liệu đăng nhập bằng DPAPI, hai chiều, thay đổi đồng thời và các chế độ bằng HTTP mô phỏng.
- Gói dùng API token cá nhân để xác định chủ sở hữu và kiểm tra quyền. Mỗi job thiết lập riêng. Chạy sync-all.bat để theo dõi chung. Mỗi tiến trình giữ khóa trên các thư mục nó theo dõi.
- Dashboard chỉ thống kê liên kết từ gói Windows đã đăng ký. Watcher và CLI đời trước không gửi heartbeat. Thời gian giữa các lần gửi gồm một vòng xử lý và 15 giây chờ. Chọn Refresh để xem trạng thái mới.
- Auto chỉ tự ghi thay đổi riêng Jenkinsfile. Cấu hình toàn job yêu cầu Admin và xác nhận qua review.bat. Khi dùng SCM, Jenkinsfile vẫn ở Git.
- [ ] Kiểm thử thực tế: dùng hai máy cho một job, thử thay đổi đồng thời, mất mạng, đóng cửa sổ, khởi động lại Jenkins, thu hồi quyền và thử phục hồi. Không xóa job khi mất file local.

## Pipeline Script Sync 2.3.0 — cải thiện và kiểm thử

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
