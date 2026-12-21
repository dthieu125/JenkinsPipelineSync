# Pipeline Script Sync — Jenkins plugin + local watcher

Đồng bộ script Pipeline giữa **Jenkins** và **file local**:

- **Watcher chạy trên máy dev** (PowerShell thuần, không cần cài gì) theo dõi thư mục script bằng `FileSystemWatcher`.
- Sửa file local → watcher tự **report diff lên Jenkins**.
- Admin Jenkins thấy **banner đỏ trên mọi trang** + mục **Manage Jenkins → Script Sync** để xem side-by-side diff và **Push** / **Dismiss**. Job có thay đổi cũng hiện badge **Script Sync (n)**.
- Sửa script trên Jenkins → watcher **tự pull** về file local.
- Cả hai bên cùng sửa → **conflict**: watcher mở `code --diff` trong VS Code để giải quyết thủ công (chỉ mở một lần cho mỗi cặp revision xung đột).

Artifact plugin đã build sẵn, có version: [`dist/pipeline-script-sync-2.0.0.hpi`](../dist/pipeline-script-sync-2.0.0.hpi). Bản [`dist/pipeline-script-sync-1.0.0.hpi`](../dist/pipeline-script-sync-1.0.0.hpi) vẫn được giữ cho cài đặt cũ. Xem lịch sử thay đổi tại [`CHANGELOG.md`](../CHANGELOG.md).

## 1. Thành phần

```
pipeline-script-sync/                # Jenkins plugin (Java 17, Jenkins >= 2.479.3)
  target/pipeline-script-sync-2.0.0.hpi  # artifact sau khi build
dist/
  pipeline-script-sync-2.0.0.hpi     # artifact 2.0.0 cài lên Jenkins (hiện tại)
  pipeline-script-sync-1.0.0.hpi     # artifact 1.0.0 (cho cài đặt cũ)
watcher/
  setup.ps1                          # wizard đăng ký thiết bị (PowerShell 5.1+)
  watcher.ps1                        # watcher phía máy dev (PowerShell 5.1+)
  config.sample.json                 # cấu hình mẫu kiểu device token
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

2. **Cài lên Jenkins thật:** Manage Jenkins → Plugins → Advanced → Upload Plugin → chọn `dist/pipeline-script-sync-2.0.0.hpi` (hoặc file versioned trong `pipeline-script-sync/target/` sau khi build). Bản `dist/pipeline-script-sync-1.0.0.hpi` vẫn có thể cài cho hệ thống cũ; 2.0.0 giữ tương thích Basic auth admin và contract endpoint hiện có.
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

- `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi`
- `dist/pipeline-script-sync-2.0.0.hpi` (do `build.ps1` copy)
- `dist/pipeline-script-sync-1.0.0.hpi` được giữ nguyên; build không xoá artifact cũ trong `dist/`.

## 3. Đăng ký thiết bị và cấu hình watcher

Device token là cách cấu hình khuyến nghị. Token cho phép watcher đọc script Pipeline và report thay đổi đang chờ review, nhưng **không** thể push, dismiss, revoke hay quản lý enrollment. Các thao tác admin vẫn thực hiện trên Jenkins.

### 3.1 Tạo mã enrollment một lần

1. Đăng nhập Jenkins bằng tài khoản admin.
2. Mở **Manage Jenkins → Script Sync**.
3. Trong mục **Device enrollment**, bấm **Generate enrollment code**.
4. Copy mã trên trang hiển thị một lần. Mã gồm 32 ký tự Crockford Base32, hiển thị thành 8 nhóm 4 ký tự, hết hạn sau **15 phút**, chỉ dùng được một lần; tạo mã mới sẽ vô hiệu hoá mã cũ. Jenkins không lưu mã thô, chỉ lưu hash SHA-256.

### 3.2 Chạy wizard setup

Trên máy Windows, tại thư mục gốc của repo:

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"
```

Wizard sẽ hỏi:

- thư mục watch (phải tồn tại, chứa các file `.groovy`),
- tên thiết bị (mặc định `%COMPUTERNAME`),
- mã enrollment (nhập trực tiếp, không truyền qua command line và không ghi ra đĩa).

Tham số tuỳ chọn: `-WatchFolder`, `-DeviceName`, `-Config` (mặc định `config.json` cạnh `setup.ps1`), `-Force` (thay config hiện có không cần xác nhận; vẫn tạo backup).

Wizard kiểm tra dữ liệu, gửi `{code, deviceName}` tới `/script-sync-api/enroll`, thử token mới bằng `GET /script-sync-api/jobs`, backup config/token cũ thành `<tên>.bak-yyyyMMdd-HHmmss`, mã hoá token bằng Windows DPAPI (user hiện tại, máy hiện tại), ghi `<config>.token`, và ghi config kiểu mới:

```json
{
  "JenkinsUrl": "http://localhost:8080/jenkins",
  "WatchFolder": "C:\\work\\pipeline-scripts",
  "TokenFile": "config.json.token",
  "JobMap": {
    "team/app/deploy.groovy": "team/app/deploy",
    "deploy.groovy": "folder/deploy-job"
  },
  "DebounceMs": 2000,
  "RescanSec": 30
}
```

`TokenFile` được ghi dưới dạng đường dẫn tương đối so với file config để có thể di chuyển config và token cùng nhau; đường dẫn tuyệt đối cũng được chấp nhận. Nếu config đã tồn tại, wizard hỏi `The config file exists. Replace it? A backup will be saved beside it [y/N]` trước khi enroll; trả lời khác `y`/`yes` sẽ thoát mà không tạo device. `JobMap` cũ được giữ lại; `DebounceMs`/`RescanSec` chỉ được copy khi là số nguyên hợp lệ trong phạm vi cho phép; `UserId`/`ApiTokenEnv` legacy không được copy.

URL `http://` tới máy không phải localhost sẽ in cảnh báo vì token đi trong header không mã hoá. Production nên dùng HTTPS.

### 3.3 Các field config

| Field | Bắt buộc | Mô tả |
|---|---|---|
| `JenkinsUrl` | Có | URL gốc Jenkins, **bao gồm context path** nếu có (ví dụ `http://localhost:8080/jenkins`). |
| `WatchFolder` | Có | Thư mục chứa script `.groovy`; watcher theo dõi đệ quy cả thư mục con. Phải tồn tại khi khởi động. |
| `TokenFile` | Có (kiểu device) | File token được DPAPI bảo vệ, do `setup.ps1` tạo. Đường dẫn tương đối tính từ thư mục file config. |
| `JobMap` | Không | Map đường dẫn tương đối → tên job đầy đủ. Key nhận `\` hoặc `/`, không phân biệt hoa thường, có hoặc không có `.groovy`. |
| `DebounceMs` | Không | Thời gian chờ sau sửa file, mili giây (mặc định `2000`). |
| `RescanSec` | Không | Chu kỳ quét hai chiều định kỳ, giây (mặc định `30`). Backoff tối đa 300 giây khi API lỗi. |
| `UserId` | Legacy | User id Jenkins dùng cùng `ApiTokenEnv` khi không có `TokenFile`. |
| `ApiTokenEnv` | Legacy | Tên biến môi trường chứa API token Jenkins (mặc định `JENKINS_API_TOKEN`). |

### 3.4 Token file và DPAPI

- Token file chứa ciphertext DPAPI, không phải chuỗi `pss_...`. File gắn với user Windows và máy hiện tại, **không portable**. Copy sang user/máy khác sẽ lỗi rõ ràng `cannot be decrypted`; hãy chạy lại `setup.ps1` trên máy đó.
- Không để token file trong thư mục chia sẻ/cloud sync. Không copy hay commit: `.gitignore` bỏ qua file `*.token` và, với config mặc định `watcher/config.json`, file state cùng các backup config/token có timestamp. Đường dẫn config tuỳ biến qua `-Config` và các backup của chúng không được bỏ qua tự động.
- Tuỳ chọn siết quyền NTFS bằng `icacls` (chỉnh đường dẫn theo thực tế):

  ```powershell
  icacls "$env:USERPROFILE\pipeline-sync\config.json.token" /inheritance:r /grant:r "$($env:USERNAME):(R,W)"
  ```

- Nếu mất thiết bị hoặc cài lại máy, mở **Manage Jenkins → Script Sync** và bấm **Revoke** cạnh device đó; token ngừng hoạt động ngay từ request kế tiếp. Device cũ chuyển sang `REVOKED` (giữ lại để audit, chỉ bị xoá khi danh sách đạt giới hạn 100 thiết bị). Sau đó chạy lại `setup.ps1` với mã mới.

### 3.5 Chạy watcher

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config .\watcher\config.json
```

Watcher in chế độ xác thực (`device token` hoặc `legacy Basic`), thư mục watch, file state và đường dẫn token file (không bao giờ in token). State lưu cạnh config tại `<config>.state.json`.

### 3.6 Theo dõi đệ quy và mapping

Watcher duyệt `WatchFolder` đệ quy (bỏ qua junction/symbolic link, cảnh báo một lần mỗi session) và `FileSystemWatcher` cũng theo dõi thư mục con. Tên job là đường dẫn tương đối dùng `/`, bỏ `.groovy`:

- `deploy.groovy` → `deploy`
- `team/app/deploy.groovy` → `team/app/deploy`

`JobMap` ghi đè tên suy ra. Thứ tự tra cứu (không phân biệt hoa thường):

1. Đường dẫn tương đối có đuôi, ví dụ `team/app/deploy.groovy`.
2. Đường dẫn tương đối không đuôi, ví dụ `team/app/deploy`.
3. Chỉ với file nằm trực tiếp trong `WatchFolder`: key phẳng legacy (`deploy.groovy` hoặc `deploy`).
4. Còn lại dùng đường dẫn tương đối không đuôi.

Key phẳng không bao giờ áp cho file lồng trong thư mục con. Watcher in `[map]` một lần cho mỗi file mỗi session khi tên job khác tên file.

### 3.7 Lần chạy đầu và `-InitialPull`

Watcher **không bao giờ** gọi `POST /script-sync-api/push`, không tạo job Jenkins, và không ghi đè bên nào ở lần tiếp xúc đầu. Với file local chưa có state:

| Tình huống | Watcher làm gì |
|---|---|
| Job không tồn tại (`404`) | `[skip] job '...' does not exist on Jenkins; not creating it.`; state để trống, rescan kiểm tra lại. |
| Job không dùng inline script | `[skip] job '...' is not inline`; state để trống, rescan kiểm tra lại. |
| Job tồn tại, hash giống local | `[seed] '...' already matches job '...'; no action.` và lưu hash. |
| Job tồn tại, hash khác local | `[report] '<relative path>' -> job '<job>'; waiting for review (id=...)`; tạo pending change để review, không bên nào bị sửa. |
| Có `-InitialPull`, file đã tồn tại lúc khởi động | `[pull] initial sync ...`; script từ Jenkins ghi vào file local (giữ nguyên trạng thái BOM UTF-8) và lưu hash. |
| Có `-InitialPull`, file được tạo sau khi watcher chạy | Áp dụng quy tắc tiếp xúc đầu bình thường; file mới không bị ghi đè. |

Sau lần tiếp xúc đầu, máy trạng thái hai chiều giữ nguyên:

| File local | Script trên Jenkins | Hành động của watcher |
|---|---|---|
| Đổi | Không đổi | `[report]` — đăng ký pending change để review trên Jenkins |
| Không đổi | Đổi | `[pull]` — cập nhật file local từ Jenkins |
| Đổi | Đổi | `[conflict]` — mở `code --diff` trong VS Code để xử lý thủ công (một lần mỗi cặp revision) |
| Giống nhau | Giống nhau | Không làm gì |

Hành vi bổ sung:

- Sau khi report, watcher giữ file local và **không pull đè** trong lúc chờ review.
- Nếu pending change bị **Dismiss**, watcher giữ file local và không report lại đúng revision đó cho tới khi file đổi.
- File `.groovy` rỗng bị bỏ qua với `[skip]`; job non-inline bị bỏ qua với log trên. Log skip được gom một lần cho mỗi file/lý do mỗi session.
- Sự kiện `Deleted`/`Renamed` được đối soát; state key vẫn là đường dẫn tuyệt đối nên state 1.0.0 của file ở thư mục gốc được tái sử dụng. File diff tạm nằm ở `%TEMP%\pipeline-script-sync`, được dọn khi thoát và file cũ hơn 1 ngày bị xoá.
- Nếu `FileSystemWatcher` báo tràn buffer, watcher in `[warn] watcher buffer overflow; scheduling a full rescan` và quét lại toàn bộ đệ quy ở vòng lặp kế tiếp.
- Nếu device token bị revoke hoặc không hợp lệ, watcher in cảnh báo `[auth] device token rejected ...` một lần, tiếp tục chạy với backoff và chỉ dùng token mới sau khi chạy lại `setup.ps1` rồi khởi động lại watcher.

Watcher yêu cầu Windows PowerShell 5.1+.

### 3.8 Cấu hình legacy (Jenkins user + API token)

Config 1.0.0 với `UserId` và `ApiTokenEnv` vẫn hoạt động, không cần device token. User Jenkins cần quyền **ADMINISTER**.

1. Tạo API token: avatar → **Security** → **Add new token** → đặt tên `script-sync`.
2. Đặt token vào biến môi trường (mở terminal mới sau khi set):

   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```
3. Dùng config không có `TokenFile`:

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

   Nếu có cả `TokenFile` và `UserId`, watcher dùng device token và cảnh báo bỏ qua field legacy. Config legacy vẫn có watcher đệ quy, mapping theo đường dẫn tương đối và lần chạy đầu an toàn (không push).

Watcher cảnh báo nếu URL không phải localhost dùng HTTP thường vì API token đi trong header `Authorization`. Để chuyển sang device token, chạy `setup.ps1` rồi revoke device cũ (nếu có) hoặc xoá API token cũ trong Jenkins.

## 4. Quy trình review trên Jenkins

1. Sửa `deploy.groovy` trong `WatchFolder` → watcher hiện `[report]` → Jenkins hiện banner (chỉ admin): *"N local pipeline script change(s) awaiting review"*.
2. Vào **Manage Jenkins → Script Sync** → xem cột Status (`PENDING` / `STALE` / `APPLIED` / `DISMISSED`), thời gian đã format, người report, file local. Có thể lọc theo status và bấm **Prune expired** để dọn entry terminal hết hạn.
3. Nhấn **View diff** → xem side-by-side + unified diff → **Push to Jenkins** hoặc **Dismiss**. Cả hai nút đều hỏi xác nhận, gửi CSRF crumb và hiển thị kết quả (`APPLIED`, `STALE`, `NOT_ACTIONABLE`, `ERROR`, `DISMISSED`, ...) trên trang chi tiết.
4. Push sẽ **từ chối an toàn (STALE)** nếu script trên Jenkins đã đổi sau khi report — diff được tính lại theo script mới nhất, không ai mất thay đổi của ai.
5. Nút Push/Dismiss bị ẩn khi change đã ở trạng thái terminal. Job có thay đổi cần xử lý hiện link **Script Sync (n)** (chỉ đếm change actionable).

> **Lưu ý sandbox:** Plugin giữ nguyên cờ `sandbox` của `CpsFlowDefinition` hiện có trên job khi push. Nếu job đang là non-sandbox (trusted), script push vào sẽ chạy ngoài sandbox ở lần build tiếp theo. Hãy kiểm soát quyền `ADMINISTER`/API token và review diff cẩn thận trước khi push.

## 5. REST API (cho watcher hoặc tool khác)

Base path: `/script-sync-api`

Hai loại xác thực:

- **Admin:** session Jenkins hoặc HTTP Basic với user + API token Jenkins. Request admin giữ nguyên mọi hành vi 1.0.0 và gọi được mọi endpoint.
- **Device token:** header `X-Script-Sync-Token: pss_...` do `/script-sync-api/enroll` trả về một lần. Device token chỉ gọi được `GET /jobs`, `GET /status`, `GET /pull`, `POST /report`; `push`, `dismiss`, `revoke` trả `403 FORBIDDEN`.

`POST /script-sync-api/enroll` cố ý không cần xác thực; mã enrollment một lần chính là credential. Các endpoint khác không cho anonymous; request không có session/Basic admin và không có device header hợp lệ giữ nguyên response `403` của Jenkins. Admin thắng khi cả hai cùng có mặt.

| Endpoint | Method | Auth | Body / Query | Trả về |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Admin hoặc device | – | danh sách job + `scriptHash`, `definitionType`, `actionableChanges`, số `pendingChanges` actionable |
| `/script-sync-api/status?job=X` | GET | Admin hoặc device | query `job` | hash, `definitionType`, số change actionable và mảng `actionableChanges` của 1 job |
| `/script-sync-api/pull?job=X` | GET | Admin hoặc device | query `job` | script hiện tại của job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | Admin hoặc device | JSON `{jobFullName, script, localPath?, note?}` | `REPORTED`/`UNCHANGED` + unified diff; report từ device có `reportedBy` = `device:<tên>` |
| `/script-sync-api/enroll` | POST | Mã một lần | JSON `{code, deviceName}` | `200 ENROLLED` kèm `deviceId`, `deviceName`, `token`, `createdAt`; token chỉ hiện một lần |
| `/script-sync-api/revoke` | POST | Chỉ admin | JSON `{deviceId}` | `REVOKED` kèm `alreadyRevoked`, hoặc `404 DEVICE_NOT_FOUND` |
| `/script-sync-api/push` | POST | Chỉ admin | JSON `{id}` hoặc `{jobFullName, script}` | `APPLIED`/`STALE`/`UNCHANGED` hoặc mã lỗi; device token nhận `403 FORBIDDEN` |
| `/script-sync-api/dismiss` | POST | Chỉ admin | JSON `{id}` | `DISMISSED`; device token nhận `403 FORBIDDEN` |

Lưu ý:

- Các endpoint thay đổi state chỉ nhận **POST** với `Content-Type: application/json`; content type khác trả `415`, gọi GET bị từ chối. Body giới hạn 2 MB (`413 TOO_LARGE`); script giới hạn 1 MB và không được rỗng/toàn khoảng trắng.
- Mã lỗi HTTP: `400 BAD_REQUEST`, `401 UNAUTHORIZED` (device token sai/bị revoke) hoặc `INVALID_CODE`, `403 FORBIDDEN`, `404 JOB_NOT_FOUND`/`NOT_FOUND`/`DEVICE_NOT_FOUND`, `409` cho `NOT_ACTIONABLE`/`UNSUPPORTED`/`LIMIT_REACHED`/`DEVICE_LIMIT_REACHED`, `413 TOO_LARGE`, `429 TOO_MANY_ATTEMPTS` khi throttle enrollment (kèm `Retry-After`). Lỗi lưu trữ của enroll/revoke trả `500 ERROR`; các endpoint cũ giữ mapping `ERROR` kiểu 1.0.0 (`400`).
- Mã enrollment được chuẩn hoá bằng cách trim, bỏ dấu gạch/khoảng trắng và viết hoa; phải gồm 32 ký tự Crockford Base32 (`^[0-9A-HJKMNP-TV-Z]{32}$`), hết hạn sau 15 phút, dùng một lần. 10 lần thất bại trong 60 giây trả `429` kèm `Retry-After`.
- Jenkins chỉ lưu hash SHA-256 của device token và mã enrollment. Device token bắt đầu bằng `pss_` (47 ký tự, 256 bit) và chỉ trả về một lần ở `/enroll` với `Cache-Control: no-store`.
- `scriptHash` là SHA-256 hex lowercase trên UTF-8 bytes, khớp với watcher PowerShell kể cả tiếng Việt và CRLF/LF. `localPath`/`note` được cắt bớt theo giới hạn metadata của plugin.
- API được miễn CSRF crumb vì tự xác thực mọi request và mutation chỉ nhận JSON. Form dashboard (`generateCode`, `revoke-<id>`, `prune`, `push`, `dismiss`) vẫn dùng CSRF crumb.
- Không gửi token hoặc API token qua HTTP thường tới Jenkins không phải localhost.

Ví dụ:

```powershell
# Admin API token
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers

# Device token (setup.ps1 / enroll trả về một lần)
$tokenHeaders = @{ 'X-Script-Sync-Token' = '<pss_...>' }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $tokenHeaders
```

## 6. Gợi ý trải nghiệm VS Code (giải gốc rễ "không có gợi ý")

Cài 2 extension trong VS Code:

- **Jenkins CI** (`valeryjanush.src-jenkins-ci`) — hoàn thiện cú pháp, snippet pipeline.
- **Groovy Lint** (hoặc **Groovy** extension) — highlight + lint Groovy.

Kết hợp với `code --diff` từ watcher khi có conflict → trải nghiệm gần như edit script ngay trong VS Code có gợi ý.

## 7. Khắc phục sự cố

| Hiện tượng | Nguyên nhân / cách xử lý |
|---|---|
| `401 UNAUTHORIZED` / `[auth] device token rejected` | Device token đã bị revoke hoặc không hợp lệ. Tạo mã mới trong **Manage Jenkins → Script Sync**, chạy lại `setup.ps1`, rồi khởi động lại watcher. |
| `403 Forbidden` từ watcher | Với Basic auth legacy: API token sai/hết hạn hoặc user thiếu `ADMINISTER`. Với device token: reverse proxy có thể đang bỏ header `X-Script-Sync-Token` (kiểm tra cấu hình proxy) hoặc Jenkins trả trang access-denied. |
| `setup.ps1` báo token file cannot be decrypted | Token file DPAPI được copy từ user Windows hoặc máy khác. Chạy lại `setup.ps1` trên máy này với mã enrollment mới. |
| `setup.ps1` báo `INVALID_CODE` | Mã đã hết hạn (15 phút), đã dùng, hoặc bị mã mới thay thế. Tạo mã mới và thử lại. |
| `setup.ps1` báo `DEVICE_LIMIT_REACHED` | Đã có 100 device và không có device nào bị revoke. Revoke bớt device không dùng trong dashboard rồi tạo mã mới. |
| `setup.ps1` báo không tìm thấy Script Sync API | `JenkinsUrl` thiếu context path (ví dụ `/jenkins`) hoặc chưa cài plugin 2.0.0. |
| `[skip] job ... is not inline` | Job dùng "Pipeline script from SCM" — plugin chỉ hỗ trợ inline script. |
| `[skip] job '...' does not exist on Jenkins; not creating it.` | Job đích không tồn tại. Tạo job trên Jenkins hoặc sửa `JobMap`; watcher không bao giờ tạo job. |
| Watcher trả `404` | `JenkinsUrl` thiếu context path (ví dụ `/jenkins`) hoặc tên job trong `JobMap` sai. File lồng nhau suy ra `folder/sub/job` từ đường dẫn tương đối. |
| Banner không xuất hiện | Chưa có change ở trạng thái PENDING/STALE, user hiện tại không phải admin, hoặc change đã applied/dismissed; kiểm tra log watcher. |
| Watcher không thấy thay đổi | File phải nằm dưới `WatchFolder` và có đuôi `.groovy`; junction/symbolic link bị bỏ qua (cảnh báo một lần mỗi session). Sự kiện xoá/đổi tên cũng được xử lý. |
| Watcher lặp lại thay đổi local sau khi bị Dismiss | Hành vi có chủ đích: revision local đã bị dismiss được giữ lại và không report lại cho tới khi file đổi. |
| Watcher không tìm thấy config/token | Đảm bảo `watcher\config.json` và `TokenFile` tồn tại; với config legacy kiểm tra biến môi trường `ApiTokenEnv` có trong terminal hiện tại. |
| Lần chạy đầu report khác nhau thay vì push | Đúng thiết kế 2.0.0: watcher không push ở lần tiếp xúc đầu. Review pending change trong **Manage Jenkins → Script Sync**, hoặc dùng `-InitialPull` cho file đã tồn tại lúc khởi động nếu Jenkins là nguồn chuẩn. |
| `java`/`mvn` not found khi build | Cài JDK 17+ và Maven 3.9+, hoặc set `JAVA_HOME`/`MAVEN_HOME`; `build.ps1` chỉ tự load `%USERPROFILE%\tools\env.ps1` nếu máy bạn có file helper đó. |
| Maven OOM khi build | paging file nhỏ + RAM ít: dùng `-DforkCount=0` khi chạy test, và `-XX:+UseSerialGC`. |

## 8. Cấu trúc code (tham khảo nhanh)

- `PluginImpl` — lưu change, device và mã enrollment đang hoạt động vào `plugins/pipeline-script-sync.xml` (XStream), gom save theo từng nghiệp vụ, giới hạn dung lượng.
- `PendingChange` / `ChangeStatus` — model + vòng đời `PENDING → APPLIED | DISMISSED | STALE`.
- `SyncDevice` / `EnrollmentCode` — metadata device (hash token, revoke) và mã một lần (hash mã, hạn, đã dùng); không lưu secret thô.
- `SyncActor` — principal admin hoặc device truyền vào `SyncService`.
- `SyncAuthService` — tạo mã enrollment, băm, enroll, xác thực device, revoke, throttle thất bại và dọn dữ liệu.
- `ScriptSyncCrumbExclusion` — miễn CSRF crumb cho `/script-sync-api/*`.
- `DiffService` — unified + side-by-side diff (`java-diff-utils`); segment văn bản thô được Jelly escape đúng một lần.
- `SyncService` — nghiệp vụ: report actor-aware, push/pushScript/dismiss, serialize mutation, validate dùng chung, audit log, hash SHA-256.
- `ScriptSyncApi` — REST `UnprotectedRootAction` tại `/script-sync-api/*`; xác thực admin hoặc device, phân quyền endpoint, mutation chỉ POST, validate JSON/kích thước, `enroll`, `revoke`.
- `SyncDashboard` (ManagementLink) — trang tại `/manage/script-sync/` với enrollment, trang mã một lần, bảng/revoke device, filter, prune, diff chi tiết và push/dismiss.
- `SyncBannerDecorator` (PageDecorator) — banner toàn trang, chỉ hiển thị cho admin.
- `SyncActionFactory` + `SyncBadgeAction` — link "Script Sync (n)" trên từng job, chỉ đếm change actionable.
- `watcher/setup.ps1` — wizard đăng ký thiết bị trên Windows (token DPAPI, backup config, kiểm tra kết nối).
- `watcher/watcher.ps1` — FileSystemWatcher + máy trạng thái 2 chiều có lưu state (report/pull/conflict/dismiss), xác thực device token hoặc legacy Basic, mapping đệ quy, lần chạy đầu an toàn.
- `build.ps1` / `build.bat` — build một lệnh, xuất artifact `.hpi` có version trong `target/` và `dist/`.
