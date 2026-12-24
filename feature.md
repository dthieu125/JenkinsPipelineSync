# Roadmap còn lại — Pipeline Script Sync

Phase A (onboarding + an toàn) đã được triển khai trong bản 2.0.0; Phase B (export/import inline, validation, history + rollback) đã được triển khai trong bản 2.1.0. Phase C vẫn là việc tương lai. Các kiểm tra thủ công trên Jenkins dev thật chưa chạy vẫn được ghi nhận là còn pending.

## Phase A — việc còn lại trước khi release

- Chạy Task 29 trong `docs/superpowers/plans/2026-12-17-pipeline-script-sync-2.0.0.md`: 16 kiểm tra thủ công trên Windows PowerShell 5.1 với Jenkins dev chạy bằng `mvn hpi:run`. Gồm enrollment wizard, code dùng một lần/hết hạn, backup config, URL sai, map thư mục đệ quy, lần chạy đầu (seed/report/skip), `-InitialPull`, revoke, config legacy Basic, token không portable sang máy/user khác, rename/delete, dashboard.
- Cân nhắc đổi ngày CHANGELOG 2.0.0 từ `2026-12-17` thành ngày release thực tế.
- Đánh giá lại cảnh báo Maven có sẵn: `java-diff-utils` được bundle nhưng chưa khai báo trong `hpi.bundledArtifacts`.
- Có thể bổ sung test harness PowerShell (Pester) nếu muốn tự động hóa watcher/setup; hiện các phần này chỉ được kiểm tra bằng script tạm và kiểm tra thủ công.
- Device token hiện áp dụng cho toàn bộ pipeline job; nếu cần giới hạn theo job/folder thì làm ở Phase C hoặc một spec riêng.

## Phase B — quản lý và bảo vệ script inline (đã hoàn thành trong 2.1.0)

Đã triển khai theo spec/plan `docs/superpowers/specs/2026-12-22-pipeline-script-sync-2.1.0-design.md` và `docs/superpowers/plans/2026-12-22-pipeline-script-sync-2.1.0.md`, build artifact `dist/pipeline-script-sync-2.1.0.hpi` (giữ nguyên 1.0.0 và 2.0.0):

1. **Export/import toàn bộ job inline** — hoàn thành.
   - Admin REST `GET /script-sync-api/export` (paged cursor) và `POST /script-sync-api/import` (`dryRun`, `createMissing`, `skipValidation`), báo `unsupported`.
   - Script `watcher/export.ps1`, `watcher/import.ps1`, helper `watcher/script-sync-cli.ps1`, mẫu `watcher/config.admin.sample.json`; mapping theo folder/relative path, manifest, backup khi `-Force`, dry-run, chỉ tạo job mới trong folder cha đã tồn tại (sandbox `true`).
   - Test Java API + simulation harness PowerShell.

2. **Validate script trước khi push/import/rollback** — hoàn thành.
   - `ScriptValidator` compile Groovy/CPS + validate Declarative (`pipeline-model-definition`), fail-closed nếu thiếu plugin; `422 VALIDATION_FAILED` với lỗi line/column/source; admin override `skipValidation` trên API/dashboard/import script.
   - Chỉ áp dụng cho Pipeline job inline; không tạo job ngoài ý muốn.

3. **Lịch sử version và rollback** — hoàn thành.
   - `ScriptVersion` lưu baseline (`system`) + các version applied (push/direct-push/import/rollback) với actor admin đã xác thực; giới hạn cấu hình được (mặc định 50 version/job, 16 MiB, 90 ngày) và prune.
   - Dashboard mục Version history + settings, trang `/manage/script-sync/history/?job=...` xem unified/side-by-side diff, rollback có confirm + CSRF, tạo version mới và reconcile pending changes.

4. **Gia cố nền tảng cho B** — hoàn thành.
   - Test hồi quy cho validation/history/persistence/rollback/UI/API; giữ nguyên attribution chống chéo actor từ 2.0.0.
   - Còn lại: các kiểm tra thủ công trên Jenkins dev thật của checklist Task 17 trong plan 2.1.0 (parse/simulation PowerShell đã chạy tự động; Java test 121 pass, 1 skip có sẵn) chưa chạy trong môi trường thật, ghi nhận pending. Task 29 của Phase A cũng vẫn pending.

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

1. Chạy kiểm tra thủ công còn pending cho Phase A (Task 29) và Phase B (Task 17 plan 2.1.0) trên Jenkins dev + Windows PowerShell 5.1 thật.
2. Làm Phase C theo từng phần nhỏ: CLI/VS Code trước, rồi Git/PR, rồi phân quyền scoped và conflict web.

## Ghi chú trạng thái

- 2.1.0 đã build và commit artifact `dist/pipeline-script-sync-2.1.0.hpi`; `dist/pipeline-script-sync-1.0.0.hpi` và `dist/pipeline-script-sync-2.0.0.hpi` giữ nguyên.
- Không có kết quả kiểm tra thủ công Jenkins thật nào được ghi nhận trong repo; mọi mục manual trong plan 2.1.0 Task 17 và Phase A Task 29 vẫn để pending cho tới khi thực sự chạy.
