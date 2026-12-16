# Pipeline Script Sync — Jenkins plugin + local watcher

Đồng bộ script Pipeline giữa **Jenkins** và **file local**:

- **Watcher chạy trên máy dev** (PowerShell thuần, không cần cài gì) theo dõi thư mục script bằng `FileSystemWatcher`.
- Sửa file local → watcher tự **report diff lên Jenkins**.
- Admin Jenkins thấy **banner đỏ trên mọi trang** + mục **Manage Jenkins → Script Sync** để xem side-by-side diff và **Push** / **Dismiss**. Job có thay đổi cũng hiện badge **Script Sync (n)**.
- Sửa script trên Jenkins → watcher **tự pull** về file local.
- Cả hai bên cùng sửa → **conflict**: watcher mở `code --diff` trong VS Code để giải quyết thủ công (chỉ mở một lần cho mỗi cặp revision xung đột).

Artifact plugin đã build sẵn, có version: [`dist/pipeline-script-sync-1.0.0.hpi`](../dist/pipeline-script-sync-1.0.0.hpi). Xem lịch sử thay đổi tại [`CHANGELOG.md`](../CHANGELOG.md).

## 1. Thành phần

```
pipeline-script-sync/                # Jenkins plugin (Java 17, Jenkins >= 2.479.3)
  target/pipeline-script-sync-1.0.0.hpi  # artifact sau khi build
dist/
  pipeline-script-sync-1.0.0.hpi     # artifact cài lên Jenkins (versioned)
watcher/
  watcher.ps1                        # watcher phía máy dev (PowerShell 5.1+)
  config.sample.json                 # cấu hình mẫu
docs/USAGE.md                        # tài liệu này
CHANGELOG.md                         # lịch sử version
LICENSE                              # MIT License
```

## 2. Cài plugin lên Jenkins

1. **Cách gỡ lỗi nhanh (dev server):**
   ```powershell
   cd pipeline-script-sync
   mvn hpi:run
   ```
   Jenkins chạy tại `http://localhost:8080/jenkins/` (admin không mật khẩu trong chế độ dev). Lưu ý context path `/jenkins` theo cấu hình trong `pom.xml`.

   Nếu `java`/`mvn` chưa có trên `PATH`, hãy cài JDK 17+ và Maven 3.9+ rồi set `JAVA_HOME`/`MAVEN_HOME`. Repo không kèm file `%USERPROFILE%\tools\env.ps1`; nếu máy bạn có helper đó thì có thể load trước khi chạy.

2. **Cài lên Jenkins thật:** Manage Jenkins → Plugins → Advanced → Upload Plugin → chọn `dist/pipeline-script-sync-1.0.0.hpi` (hoặc file versioned trong `pipeline-script-sync/target/` sau khi build).
3. Yêu cầu: Jenkins **≥ 2.479.3**. Plugin khai báo dependency với `workflow-job`, `workflow-cps` (và các transitive dependency như `workflow-api`, `workflow-step-api`, `workflow-support`, `script-security`, `scm-api`, `structs`, `ionicons-api`). Jenkins sẽ tự resolve/cài các dependency cần thiết từ Update Center khi upload HPI.

### Build từ source

```powershell
.\build.ps1
# hoặc bỏ qua test:
.\build.ps1 -SkipTests
```

Hoặc trực tiếp:

```powershell
cd pipeline-script-sync
mvn -B clean package
```

Kết quả có version:

- `pipeline-script-sync/target/pipeline-script-sync-1.0.0.hpi`
- `dist/pipeline-script-sync-1.0.0.hpi` (do `build.ps1` copy)

## 3. Tạo API token và cấu hình watcher

1. Jenkins → click avatar → **Security** → **Add new token** → đặt tên `script-sync` → copy token. User sở hữu token phải có quyền Jenkins **ADMINISTER**.
2. Đặt token vào biến môi trường (không lưu token vào file config):
   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```
   Mở terminal mới sau khi set.
3. Copy `watcher\config.sample.json` thành `watcher\config.json`, sửa các field:

   ```json
   {
     "JenkinsUrl": "http://localhost:8080/jenkins",
     "UserId": "admin",
     "ApiTokenEnv": "JENKINS_API_TOKEN",
     "WatchFolder": "C:\\work\\pipeline-scripts",
     "JobMap": {
       "deploy.groovy": "folder/deploy-job"
     },
     "DebounceMs": 2000,
     "RescanSec": 30
   }
   ```

   | Field | Bắt buộc | Mô tả |
   |---|---|---|
   | `JenkinsUrl` | Có | URL gốc của Jenkins, **bao gồm context path** nếu Jenkins chạy dưới context path (ví dụ `http://localhost:8080/jenkins`). Production nên dùng HTTPS; watcher cảnh báo nếu URL không phải localhost dùng HTTP thường vì Basic auth gửi token không mã hoá. |
   | `UserId` | Có | User id Jenkins sở hữu API token; cần quyền `ADMINISTER`. |
   | `ApiTokenEnv` | Có (trong sample) | Tên biến môi trường chứa API token; mặc định `JENKINS_API_TOKEN` nếu bỏ trống. Không ghi token trực tiếp vào file. |
   | `WatchFolder` | Có | Thư mục chứa script local, mỗi job một file `.groovy`. Thư mục phải tồn tại khi khởi động. Phase 1 chỉ theo dõi file trực tiếp trong thư mục (không hỗ trợ subfolder). |
   | `JobMap` | Không | Map tên file → tên job đầy đủ trên Jenkins (ví dụ `folder/deploy-job`). Nếu bỏ qua, tên file (không phần mở rộng) được dùng làm tên job. |
   | `DebounceMs` | Không | Thời gian chờ sau khi file thay đổi trước khi sync, tính bằng ms (mặc định `2000`). |
   | `RescanSec` | Không | Chu kỳ quét hai chiều định kỳ, tính bằng giây (mặc định `30`). Khi API Jenkins lỗi, watcher tự backoff tối đa 300 giây. |

4. Chạy watcher:
   ```powershell
   powershell -ExecutionPolicy Bypass -File watcher\watcher.ps1 -Config watcher\config.json
   ```

   Lần chạy đầu, nội dung local được **push đè** lên job (local là nguồn chân lý ban đầu). Nếu muốn lấy script từ Jenkins về local trước ở lần chạy đầu, thêm `-InitialPull`:

   ```powershell
   powershell -ExecutionPolicy Bypass -File watcher\watcher.ps1 -Config watcher\config.json -InitialPull
   ```

   Watcher lưu state cạnh file config tại `<config>.state.json` (ví dụ `watcher\config.json.state.json`). Từ lần chạy sau, state này giúp watcher không push đè local lên Jenkins một cách mù quáng.

   Từ đó trở đi:

   | File local | Script trên Jenkins | Hành động của watcher |
   |---|---|---|
   | Đổi | Không đổi | `[report]` — đăng ký pending change để review trên Jenkins |
   | Không đổi | Đổi | `[pull]` — cập nhật file local từ Jenkins |
   | Đổi | Đổi | `[conflict]` — mở `code --diff` trong VS Code để xử lý thủ công |
   | Giống nhau | Giống nhau | Không làm gì |

   Hành vi bổ sung:

   - Sau khi report, watcher giữ file local và **không pull đè** trong lúc chờ review.
   - Nếu pending change bị **Dismiss** trên Jenkins, watcher giữ file local và không report lại đúng revision local đó cho tới khi bạn sửa file tiếp.
   - Pull giữ nguyên việc file local có BOM UTF-8 hay không.
   - File `.groovy` rỗng bị bỏ qua với log `[skip]`; job không dùng inline script bị bỏ qua với log `[skip] job ... is not inline`.
   - Watcher xử lý cả sự kiện `Deleted`/`Renamed`, retry đọc file khi editor đang lock, gửi body UTF-8 bytes với `Content-Type: application/json; charset=utf-8`, ghi log rõ HTTP status/body khi API lỗi, và dọn file diff tạm khi thoát (file cũ hơn 1 ngày cũng được dọn).

## 4. Quy trình review trên Jenkins

1. Sửa `deploy.groovy` trong `WatchFolder` → watcher hiện `[report]` → Jenkins hiện banner (chỉ admin): *"N local pipeline script change(s) awaiting review"*.
2. Vào **Manage Jenkins → Script Sync** → xem cột Status (`PENDING` / `STALE` / `APPLIED` / `DISMISSED`), thời gian đã format, người report, file local. Có thể lọc theo status và bấm **Prune expired** để dọn entry terminal hết hạn.
3. Nhấn **View diff** → xem side-by-side + unified diff → **Push to Jenkins** hoặc **Dismiss**. Cả hai nút đều hỏi xác nhận, gửi CSRF crumb và hiển thị kết quả (`APPLIED`, `STALE`, `NOT_ACTIONABLE`, `ERROR`, `DISMISSED`, ...) trên trang chi tiết.
4. Push sẽ **từ chối an toàn (STALE)** nếu script trên Jenkins đã đổi sau khi report — diff được tính lại theo script mới nhất, không ai mất thay đổi của ai.
5. Nút Push/Dismiss bị ẩn khi change đã ở trạng thái terminal. Job có thay đổi cần xử lý hiện link **Script Sync (n)** (chỉ đếm change actionable).

> **Lưu ý sandbox:** Plugin giữ nguyên cờ `sandbox` của `CpsFlowDefinition` hiện có trên job khi push. Nếu job đang là non-sandbox (trusted), script push vào sẽ chạy ngoài sandbox ở lần build tiếp theo. Hãy kiểm soát quyền `ADMINISTER`/API token và review diff cẩn thận trước khi push.

## 5. REST API (cho watcher hoặc tool khác)

Tất cả endpoint yêu cầu quyền Jenkins `ADMINISTER`. Xác thực bằng user id + API token qua HTTP Basic auth. Watcher dùng trực tiếp các endpoint này.

Base path: `/script-sync-api`

| Endpoint | Method | Body / Query | Trả về |
|---|---|---|---|
| `/script-sync-api/jobs` | GET | – | danh sách job + `scriptHash`, `definitionType`, `actionableChanges`, số `pendingChanges` actionable |
| `/script-sync-api/status?job=X` | GET | query `job` | hash, `definitionType`, số change actionable và mảng `actionableChanges` của 1 job |
| `/script-sync-api/pull?job=X` | GET | query `job` | script hiện tại của job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | JSON `{jobFullName, script, localPath?, note?}` | `REPORTED`/`UNCHANGED` + unified diff |
| `/script-sync-api/push` | POST | JSON `{id}` hoặc `{jobFullName, script}` | `APPLIED`/`STALE`/`UNCHANGED` hoặc mã lỗi |
| `/script-sync-api/dismiss` | POST | JSON `{id}` | `DISMISSED` |

Lưu ý:

- Các endpoint thay đổi state (`report`, `push`, `dismiss`) **chỉ nhận POST** với `Content-Type: application/json`; gọi GET sẽ bị từ chối.
- Request body giới hạn 2 MB; script giới hạn 1 MB và không được rỗng/toàn khoảng trắng ở cả report lẫn direct push.
- Mã lỗi HTTP: `400` cho input/JSON lỗi, `404` cho job/change id không tồn tại, `409` cho `NOT_ACTIONABLE`/`UNSUPPORTED`/giới hạn lưu trữ, `413` cho payload quá lớn.
- `scriptHash` là SHA-256 hex lowercase trên UTF-8 bytes, khớp với watcher PowerShell kể cả tiếng Việt và CRLF/LF.
- `localPath`/`note` được cắt bớt theo giới hạn metadata của plugin.
- Không gửi API token qua HTTP thường tới Jenkins không phải localhost.

Ví dụ:

```powershell
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers
```

## 6. Gợi ý trải nghiệm VS Code (giải gốc rễ "không có gợi ý")

Cài 2 extension trong VS Code:

- **Jenkins CI** (`valeryjanush.src-jenkins-ci`) — hoàn thiện cú pháp, snippet pipeline.
- **Groovy Lint** (hoặc **Groovy** extension) — highlight + lint Groovy.

Kết hợp với `code --diff` từ watcher khi có conflict → trải nghiệm gần như edit script ngay trong VS Code có gợi ý.

## 7. Khắc phục sự cố

| Hiện tượng | Nguyên nhân / cách xử lý |
|---|---|
| `403 Forbidden` từ watcher | Token sai/hết hạn, hoặc user không có quyền `ADMINISTER`. |
| Watcher trả `404` | `JenkinsUrl` thiếu context path (ví dụ `/jenkins`) hoặc tên job trong `JobMap` sai. |
| `[skip] job ... is not inline` | Job dùng "Pipeline script from SCM" — plugin phase 1 chỉ hỗ trợ inline script. |
| Banner không xuất hiện | Chưa có change ở trạng thái PENDING/STALE, user hiện tại không phải admin, hoặc change đã applied/dismissed; kiểm tra log watcher. |
| Watcher lặp lại thay đổi local sau khi bị Dismiss | Đây là hành vi có chủ đích: revision local đã bị dismiss được giữ lại và không report lại cho tới khi file đổi. |
| Watcher không thấy thay đổi | File phải nằm trực tiếp trong `WatchFolder` (không hỗ trợ subfolder ở phase 1) và có đuôi `.groovy`; sự kiện xoá/đổi tên cũng được xử lý. |
| Watcher không tìm thấy config/token | Đảm bảo `watcher\config.json` tồn tại và biến môi trường đặt bởi `ApiTokenEnv` có trong terminal hiện tại. |
| `java`/`mvn` not found khi build | Cài JDK 17+ và Maven 3.9+, hoặc set `JAVA_HOME`/`MAVEN_HOME`; `build.ps1` chỉ tự load `%USERPROFILE%\tools\env.ps1` nếu máy bạn có file helper đó. |
| Maven OOM khi build | paging file nhỏ + RAM ít: dùng `-DforkCount=0` khi chạy test, và `-XX:+UseSerialGC`. |

## 8. Cấu trúc code (tham khảo nhanh)

- `PluginImpl` — lưu trạng thái change vào `plugins/pipeline-script-sync.xml` (XStream), gom save theo từng nghiệp vụ, giới hạn dung lượng.
- `PendingChange` / `ChangeStatus` — model + vòng đời `PENDING → APPLIED | DISMISSED | STALE`.
- `DiffService` — unified + side-by-side diff (`java-diff-utils`); segment văn bản thô được Jelly escape đúng một lần.
- `SyncService` — nghiệp vụ: report/push/pushScript/dismiss, serialize mutation, validate dùng chung, audit log, hash SHA-256.
- `ScriptSyncApi` — REST (RootAction) tại `/script-sync-api/*`; mutation chỉ nhận POST, validate JSON/kích thước.
- `SyncDashboard` (ManagementLink) — trang review tại `/manage/script-sync/` với filter, prune, diff chi tiết và push/dismiss.
- `SyncBannerDecorator` (PageDecorator) — banner toàn trang, chỉ hiển thị cho admin.
- `SyncActionFactory` + `SyncBadgeAction` — link "Script Sync (n)" trên từng job, chỉ đếm change actionable.
- `watcher/watcher.ps1` — FileSystemWatcher + máy trạng thái 2 chiều có lưu state (push/report/pull/conflict/dismiss).
- `build.ps1` / `build.bat` — build một lệnh, xuất artifact `.hpi` có version trong `target/` và `dist/`.
