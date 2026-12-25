# Roadmap còn lại — Pipeline Script Sync

Phase A (onboarding + an toàn) đã được triển khai trong bản 2.0.0; Phase B (export/import inline, validation, history + rollback) đã được triển khai trong bản 2.1.0; Phase C (CLI/VS Code, Git/PR metadata, scope, 3-way merge, drift/snapshot, CI helpers) đã được triển khai trong bản 2.2.0. Các kiểm tra thủ công trên Jenkins dev thật chưa chạy vẫn được ghi nhận là còn pending.

## Phase A — việc còn lại trước khi release

- Chạy Task 29 trong `docs/superpowers/plans/2026-12-17-pipeline-script-sync-2.0.0.md`: 16 kiểm tra thủ công trên Windows PowerShell 5.1 với Jenkins dev chạy bằng `mvn hpi:run`. Gồm enrollment wizard, code dùng một lần/hết hạn, backup config, URL sai, map thư mục đệ quy, lần chạy đầu (seed/report/skip), `-InitialPull`, revoke, config legacy Basic, token không portable sang máy/user khác, rename/delete, dashboard.
- Cân nhắc đổi ngày CHANGELOG 2.0.0 từ `2026-12-17` thành ngày release thực tế.
- Đánh giá lại cảnh báo Maven có sẵn: `java-diff-utils` được bundle nhưng chưa khai báo trong `hpi.bundledArtifacts`.
- Có thể bổ sung test harness PowerShell (Pester) nếu muốn tự động hóa watcher/setup; hiện các phần này chỉ được kiểm tra bằng script tạm và kiểm tra thủ công.
- ~~Device token hiện áp dụng cho toàn bộ pipeline job; nếu cần giới hạn theo job/folder~~ — đã làm ở Phase C 2.2.0 (scope device, rỗng = tất cả job như cũ).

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

## Phase C — mở rộng workflow và nền tảng (đã hoàn thành trong 2.2.0)

Đã triển khai theo spec/plan `docs/superpowers/specs/2026-12-24-pipeline-script-sync-2.2.0-design.md` và `docs/superpowers/plans/2026-12-24-pipeline-script-sync-2.2.0.md`, build artifact `dist/pipeline-script-sync-2.2.0.hpi` (giữ nguyên 1.0.0, 2.0.0, 2.1.0):

1. **CLI đa nền tảng / VS Code extension** — hoàn thành.
   - `cli/scriptsync.js` Node.js >= 18 zero-dependency + wrapper `cli/bin/scriptsync` / `scriptsync.cmd`: `init`, `enroll`, `jobs`, `status`, `pull`, `push`, `diff`, `report`, `validate`, `history`, `watch`, `git-review`, `export`, `import`, `merge`, `drift`, `snapshot`; exit code 0/1/2 cho CI; state + lock + token file `0600`.
   - `vscode-extension/` wrapper mỏng gọi CLI: pull/push/diff/diff preview (`vscode.diff`)/report/status; không dependency npm.
   - Test CLI với mock HTTP server (`node --test cli/tests/scriptsync.test.js`, 8 test) và `node --check`.

2. **Review qua Git/PR** — hoàn thành.
   - `POST /report` nhận metadata tùy chọn `branch`, `commitSha`, `pullRequestUrl` (validate chặt), lưu vào pending change và hiển thị/link trên dashboard.
   - CLI `git-review` tạo branch/commit/push tùy chọn rồi report kèm metadata; dashboard nội bộ vẫn giữ cho team không dùng Git.

3. **Phân quyền theo job và nhiều người dùng** — hoàn thành.
   - Scope device (`ScopeMatcher`): rỗng/`*` = tất cả job như cũ; pattern job/folder/glob; enrollment code mang scope admin chọn; sửa scope sau qua API/dashboard; `jobs/status/pull/report` lọc/chặn ngoài scope.
   - User Jenkins non-admin item-scoped: `Item.READ` cho đọc/pull, `Item.CONFIGURE` cho report/push/validate; endpoint admin-only toàn cục vẫn cần `ADMINISTER`.

4. **3-way merge trên web** — hoàn thành.
   - `MergeService` diff3 theo dòng; `GET/POST /script-sync-api/merge`; dashboard hiển thị base/local/remote và chọn `local`/`remote`/`both`/`base` từng conflict rồi apply (CSRF), validate trước khi ghi; stale push giữ `oldScript` làm base.
   - Apply ghi history nguồn `merge`; merged trùng remote vẫn đánh dấu change `APPLIED` nhưng trả `UNCHANGED` và không thêm history.

5. **Snapshot định kỳ và phát hiện sửa ngoài quy trình** — hoàn thành.
   - `DriftAlert` lưu bền + `AsyncPeriodicWork` Chạy theo `driftCheckIntervalMinutes` (1–1440, mặc định 15); lần đầu thấy job luôn ghi baseline `snapshot`.
   - `GET/POST /script-sync-api/drift` (check/snapshot/ack/settings), dashboard mục Snapshots & drift (check now, snapshot now, ack, settings); history thêm source `snapshot`.

6. **Tích hợp CI và đồng thời** — hoàn thành.
   - `POST /script-sync-api/validate` không sửa job; direct push nhận `baseHash` tùy chọn, stale trả `409 CONFLICT` kèm `currentHash`/`expectedBaseHash`.
   - CLI `diff --check`, `drift --check`, `merge` preview trả exit 2 khi có khác biệt/conflict/drift; CLI lock theo workspace và optimistic `baseHash` phía server chống ghi đè giữa nhiều agent.

- Còn lại: các kiểm tra thủ công trên Jenkins/browser/Windows/VS Code/OS thật của Phase C (scope device, item-scoped user, periodic drift, 3-way merge UI, VS Code host thật, CLI thật trên từng OS, `git-review` với remote/PR thật) chưa chạy trong môi trường thật, ghi nhận pending. Task 29 của Phase A và Task 17 của Phase B cũng vẫn pending.

## Thứ tự đề xuất

1. Chạy kiểm tra thủ công còn pending cho Phase A (Task 29), Phase B (Task 17 plan 2.1.0), và Phase C trên Jenkins dev + browser + Windows PowerShell 5.1 + VS Code/CLI thật.
2. Mọi hạng mục Phase C đã có code/docs/tự động test cho 2.2.0; không còn hạng mục phát triển mới ngoài theo dõi manual verification.

## Ghi chú trạng thái

- 2.2.0 đã build và commit artifact `dist/pipeline-script-sync-2.2.0.hpi`; `dist/pipeline-script-sync-1.0.0.hpi`, `pipeline-script-sync-2.0.0.hpi`, `pipeline-script-sync-2.1.0.hpi` giữ nguyên.
- Đã chạy tự động cho 2.2.0: full Maven test suite 144 test (0 failure/error, 1 skip có sẵn), Node CLI mock-server suite 8/8, `node --check` cho CLI + VS Code extension.
- Không có kết quả kiểm tra thủ công Jenkins/browser/Windows/VS Code/CLI thật nào được ghi nhận trong repo; mọi mục manual trong plan 2.1.0 Task 17, Phase A Task 29, và Phase C vẫn để pending cho tới khi thực sự chạy.
