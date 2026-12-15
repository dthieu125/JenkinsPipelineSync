# Pipeline Script Sync — Jenkins plugin + local watcher

Đồng bộ script Pipeline giữa **Jenkins** và **file local**:
- **Watcher chạy trên máy dev** (PowerShell thuần, không cần cài gì) theo dõi thư mục script bằng `FileSystemWatcher`.
- Sửa file local → watcher tự **report diff lên Jenkins**.
- Người dùng Jenkins thấy **banner đỏ trên mọi trang** + mục **Manage Jenkins → Script Sync** để xem side-by-side diff và **Push** / **Dismiss**.
- Sửa script trên Jenkins → watcher **tự pull** về file local.
- Cả hai bên cùng sửa → **conflict**: watcher mở `code --diff` trong VS Code để giải quyết thủ công.

## 1. Thành phần

```
pipeline-script-sync/     # Jenkins plugin (Java 17, Jenkins >= 2.479.3)
  target/*.hpi            # artifact cài lên Jenkins
watcher/                  # watcher phía máy dev (PowerShell 5.1+)
docs/USAGE.md             # tài liệu này
```

## 2. Cài plugin lên Jenkins

1. **Cách gỡ lỗi nhanh:** chạy dev server tại repo:
   ```powershell
   . "$env:USERPROFILE\tools\env.ps1"
   cd pipeline-script-sync
   mvn hpi:run
   ```
   Jenkins chạy tại `http://localhost:8080/jenkins/` (admin không mật khẩu trong chế độ dev).
2. **Cài lên Jenkins thật:** Manage Jenkins → Plugins → Advanced → Upload Plugin → chọn `target/pipeline-script-sync.hpi`.
3. Yêu cầu: Jenkins **≥ 2.479.3**, plugin **workflow-job** và **workflow-cps** đã cài (hầu như luôn có sẵn trên mọi server dùng Pipeline).

## 3. Tạo API token và cấu hình watcher

1. Jenkins → click avatar → **Security** → **Add new token** → đặt tên `script-sync` → copy token.
2. Đặt token vào biến môi trường:
   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```
3. Copy `watcher\config.sample.json` thành `watcher\config.json`, sửa:
   - `JenkinsUrl`: URL server của bạn.
   - `UserId`: user id Jenkins của bạn.
   - `WatchFolder`: thư mục chứa script local (mỗi job một file `.groovy`).
   - `JobMap`: ánh xạ tên file → tên job (tùy chọn; mặc định tên file = tên job).
4. Chạy watcher:
   ```powershell
   powershell -ExecutionPolicy Bypass -File watcher\watcher.ps1 -Config watcher\config.json
   ```
   Lần chạy đầu, nội dung local được **push đè** lên job (local là nguồn chân lý ban đầu).
   Từ đó trở đi: sửa local → *report*; Jenkins đổi → *pull*; cả hai đổi → *conflict*.

## 4. Quy trình review trên Jenkins

1. Sửa `deploy.groovy` trong `WatchFolder` → watcher hiện `[report]` → Jenkins hiện banner:
   *"N local pipeline script change(s) awaiting review"*.
2. Vào **Manage Jenkins → Script Sync** → cột Status: `PENDING` (xanh lá) / `STALE` (cam).
3. Nhấn **View diff** → xem side-by-side + unified diff → **Push to Jenkins** hoặc **Dismiss**.
4. Push sẽ **từ chối an toàn (STALE)** nếu script trên Jenkins đã đổi sau khi report — diff được tính lại theo script mới nhất, không ai mất thay đổi của ai.

## 5. REST API (cho watcher hoặc tool khác)


| Endpoint | Method | Body / Query | Trả về |
|---|---|---|---|
| `/script-sync-api/jobs` | GET | – | danh sách job + `scriptHash` + số change |
| `/script-sync-api/status?job=X` | GET | – | hash + `definitionType` của 1 job |
| `/script-sync-api/pull?job=X` | GET | – | script hiện tại của job |
| `/script-sync-api/report` | POST | `{jobFullName, script, localPath?, note?}` | `REPORTED`/`UNCHANGED` + unified diff |
| `/script-sync-api/push` | POST | `{id}` hoặc `{jobFullName, script}` | `APPLIED`/`STALE`/`UNCHANGED` |
| `/script-sync-api/dismiss` | POST | `{id}` | `DISMISSED` |

## 6. Gợi ý trải nghiệm VS Code (giải gốc rễ "không có gợi ý")

Cài 2 extension trong VS Code:
- **Jenkins CI** (`valeryjanush.src-jenkins-ci`) — hoàn thiện cú pháp, snippet pipeline.
- **Groovy Lint** (hoặc **Groovy** extension) — highlight + lint Groovy.

Kết hợp với `code --diff` từ watcher khi có conflict → trải nghiệm gần như edit script ngay trong VS Code có gợi ý.

## 7. Khắc phục sự cố

| Hiện tượng | Nguyên nhân / cách xử lý |
|---|---|
| `403 Forbidden` từ watcher | Token sai hết hạn, hoặc user không có quyền Administer |
| `[skip] job ... is not inline` | Job dùng "Pipeline script from SCM" — plugin phase 1 chỉ hỗ trợ inline script |
| Banner không xuất hiện | Chưa có change ở trạng thái PENDING/STALE; kiểm tra log watcher |
| Maven OOM khi build | paging file nhỏ + RAM ít: dùng `-DforkCount=0` khi chạy test, và `-XX:+UseSerialGC` |
| Watcher không thấy thay đổi | file phải nằm trực tiếp trong `WatchFolder` (không hỗ trợ subfolder ở phase 1) |

## 8. Cấu trúc code (tham khảo nhanh)

- `PluginImpl` — lưu trạng thái change vào `plugins/pipeline-script-sync.xml` (XStream).
- `PendingChange` / `ChangeStatus` — model + vòng đời `PENDING → APPLIED | DISMISSED | STALE`.
- `DiffService` — unified + side-by-side diff (java-diff-utils), HTML-escaped.
- `SyncService` — nghiệp vụ: report/push/pushScript/dismiss, chống conflict bằng SHA-256 hash.
- `ScriptSyncApi` — REST (RootAction) tại `/script-sync-api/*`.
- `SyncDashboard` (ManagementLink) — trang review tại `/manage/script-sync/`.
- `SyncBannerDecorator` (PageDecorator) — banner toàn trang khi có change chờ review.
- `SyncActionFactory` + `SyncBadgeAction` — link "Script Sync (n)" trên từng job.
- `watcher/watcher.ps1` — FileSystemWatcher + máy trạng thái 2 chiều (push/report/pull/conflict).
