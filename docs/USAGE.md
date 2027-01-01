# Pipeline Script Sync — Jenkins plugin + local watcher

Đồng bộ script Pipeline giữa **Jenkins** và **file local**:

- **Watcher chạy trên máy dev** (PowerShell thuần, không cần cài gì) theo dõi thư mục script bằng `FileSystemWatcher`.
- Sửa file local → watcher tự **report diff lên Jenkins**.
- Admin Jenkins thấy **banner đỏ trên mọi trang** + mục **Manage Jenkins → Script Sync** để xem side-by-side diff và **Push** / **Dismiss**. Job có thay đổi cũng hiện badge **Script Sync (n)**.
- Sửa script trên Jenkins → watcher **tự pull** về file local.
- Cả hai bên cùng sửa → **conflict**: watcher mở `code --diff` trong VS Code để giải quyết thủ công (chỉ mở một lần cho mỗi cặp revision xung đột).

Artifact plugin đã build sẵn, có version: [`dist/pipeline-script-sync-2.3.0.hpi`](../dist/pipeline-script-sync-2.3.0.hpi). Các bản [`dist/pipeline-script-sync-2.1.0.hpi`](../dist/pipeline-script-sync-2.1.0.hpi), [`dist/pipeline-script-sync-2.0.0.hpi`](../dist/pipeline-script-sync-2.0.0.hpi) và [`dist/pipeline-script-sync-1.0.0.hpi`](../dist/pipeline-script-sync-1.0.0.hpi) vẫn được giữ cho cài đặt cũ. Xem lịch sử thay đổi tại [`CHANGELOG.md`](../CHANGELOG.md) và sơ đồ luồng hoạt động chi tiết tại [`README.md` mục How it works](../README.md#how-it-works).

**Mới trong 2.3.0**

- Vào **Manage Jenkins → Script Sync** để xem Pending và Stale, tìm theo tên job hoặc thư mục. Bấm **View diff** rồi **Back to list** để trở về đúng bộ lọc.
- Cập nhật riêng CLI và extension VS Code trên máy dev. HPI chỉ cài phần Jenkins. Extension ưu tiên job của file đang mở, chặn Pull nếu chưa lưu và cho xem Diff Preview khi xung đột.
- Khi Watch chưa có mốc đồng bộ và hai bản khác nhau, job đó dừng ở `no-baseline`. Chạy `node cli/scriptsync.js diff --job team/deploy` rồi chọn `report` để gửi duyệt, `push` để cập nhật Jenkins nếu có quyền, hoặc `pull --job team/deploy --force` để thay file local. Sao lưu phần cần giữ trước khi dùng `--force`.

**Mới trong 2.2.0 (Phase C):**

- CLI Node.js đa nền tảng `cli/scriptsync.js` (không dependency) + wrapper `cli/bin/scriptsync` / `cli/bin/scriptsync.cmd`; lệnh `init/enroll/jobs/status/pull/push/diff/report/watch/git-review/validate/export/import/history/rollback/merge/drift/snapshot`, exit code CI-friendly (`0`/`1`/`2`), token chỉ từ env/token file `0600`, khóa thư mục cho `watch`.
- VS Code extension mỏng `vscode-extension/` gọi CLI (Pull/Push/Diff/Diff Preview/Report/Status).
- Metadata Git/PR trên pending change (`branch`, `commitSha`, `pullRequestUrl`) và hiển thị/link trong dashboard.
- Scope device theo job/folder (`folder`, `folder/*`, `folder/**`, glob `*`/`**`/`?`; rỗng = tất cả job) và user Jenkins item-scoped (`Item.READ`/`Item.CONFIGURE`); sửa scope device trong dashboard.
- 3-way merge phía server + chọn xung đột trên web (base/local/remote, chọn `local|remote|both|base`).
- Snapshot định kỳ + cảnh báo drift khi script bị sửa trực tiếp trên Jenkins UI ngoài luồng report/push/import/rollback/merge.
- CI helpers: `POST /validate`, optimistic `baseHash` cho direct push (`409 CONFLICT` nếu stale), `diff --check`/`drift` exit 2.

## 1. Thành phần

```
pipeline-script-sync/                # Jenkins plugin (Java 17, Jenkins >= 2.479.3)
  target/pipeline-script-sync-2.3.0.hpi  # artifact sau khi build
dist/
  pipeline-script-sync-2.3.0.hpi     # artifact 2.3.0 cài lên Jenkins (hiện tại)
  pipeline-script-sync-2.1.0.hpi     # artifact 2.1.0
  pipeline-script-sync-2.0.0.hpi     # artifact 2.0.0
  pipeline-script-sync-1.0.0.hpi     # artifact 1.0.0 (cho cài đặt cũ)
watcher/
  setup.ps1                          # wizard đăng ký thiết bị (PowerShell 5.1+)
  watcher.ps1                        # watcher phía máy dev (PowerShell 5.1+)
  export.ps1                         # export job inline ra folder local (2.1.0)
  import.ps1                         # import folder local trở lại Jenkins (2.1.0)
  script-sync-cli.ps1                # helper dùng chung cho export/import (2.1.0)
  config.sample.json                 # cấu hình mẫu kiểu device token
  config.admin.sample.json           # cấu hình mẫu admin CLI cho export/import
  tests/                             # parse check + simulation harness PowerShell
cli/
  scriptsync.js                      # CLI Node.js >= 18 đa nền tảng, không dependency (2.3.0)
  bin/scriptsync                     # launcher POSIX
  bin/scriptsync.cmd                 # launcher Windows
  scriptsync.config.example.json     # cấu hình mẫu (token qua env/token file)
  tests/scriptsync.test.js           # test Node với mock HTTP server
vscode-extension/
  package.json                       # manifest/commands/settings (2.3.0)
  extension.js                       # wrapper child_process gọi CLI
  README.md                          # hướng dẫn extension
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

2. **Cài lên Jenkins thật:** Manage Jenkins → Plugins → Advanced → Upload Plugin → chọn `dist/pipeline-script-sync-2.3.0.hpi` (hoặc file versioned trong `pipeline-script-sync/target/` sau khi build). Các bản `dist/pipeline-script-sync-2.1.0.hpi`, `dist/pipeline-script-sync-2.0.0.hpi` và `dist/pipeline-script-sync-1.0.0.hpi` vẫn có thể cài cho hệ thống cũ; 2.2.0 tương thích ngược với 2.1.0/2.0.0 (field XML mới đều optional, scope rỗng = tất cả job như cũ, watcher 2.1.0/2.0.0 vẫn chạy).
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

- `pipeline-script-sync/target/pipeline-script-sync-2.3.0.hpi`
- `dist/pipeline-script-sync-2.3.0.hpi` (do `build.ps1` copy)
- `dist/pipeline-script-sync-2.1.0.hpi`, `dist/pipeline-script-sync-2.0.0.hpi` và `dist/pipeline-script-sync-1.0.0.hpi` được giữ nguyên; build không xoá artifact cũ trong `dist/`.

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
3. Nhấn **View diff** → xem side-by-side + unified diff → **Push to Jenkins** hoặc **Dismiss**. Cả hai nút đều hỏi xác nhận, gửi CSRF crumb và hiển thị kết quả (`APPLIED`, `STALE`, `NOT_ACTIONABLE`, `VALIDATION_FAILED`, `ERROR`, `DISMISSED`, ...) trên trang chi tiết.
4. Push sẽ **từ chối an toàn (STALE)** nếu script trên Jenkins đã đổi sau khi report — diff được tính lại theo script mới nhất, không ai mất thay đổi của ai.
5. Trước khi apply, script được validate (Groovy/CPS compile + Declarative nếu áp dụng). Script lỗi bị chặn với `VALIDATION_FAILED`, banner đỏ hiện chi tiết lỗi và change vẫn actionable để sửa hoặc tick **Skip script validation (admin override)** trước khi push. Mỗi lần push thành công được ghi vào lịch sử version của job.
6. Nút Push/Dismiss bị ẩn khi change đã ở trạng thái terminal. Job có thay đổi cần xử lý hiện link **Script Sync (n)** (chỉ đếm change actionable). Dashboard cũng có mục **Version history** (lịch sử version, settings giới hạn lưu trữ) và link mở trang history từng job (`/manage/script-sync/history/?job=...`).

> **Lưu ý sandbox:** Plugin giữ nguyên cờ `sandbox` của `CpsFlowDefinition` hiện có trên job khi push. Nếu job đang là non-sandbox (trusted), script push vào sẽ chạy ngoài sandbox ở lần build tiếp theo. Hãy kiểm soát quyền `ADMINISTER`/API token và review diff cẩn thận trước khi push.

## 5. REST API (cho watcher hoặc tool khác)

Base path: `/script-sync-api`

Ba loại xác thực:

- **Admin:** session Jenkins hoặc HTTP Basic với user + API token Jenkins có `ADMINISTER`. Request admin gọi được mọi endpoint, kể cả các endpoint mới ở 2.1.0/2.2.0 (`export`, `import`, `history`, `rollback`, `validate`, `merge`, `drift`, `device/scope`, ...).
- **User Jenkins item-scoped (2.2.0):** user không có `ADMINISTER` nhưng được Jenkins item ACL cấp quyền trên job. `Item.READ` cho phép `jobs`, `status`, `pull` với job đó; `Item.CONFIGURE` cho phép `report`, `push`, `validate` (validate của non-admin bắt buộc có `jobFullName`). Các endpoint còn lại trả `403 FORBIDDEN`.
- **Device token:** header `X-Script-Sync-Token: pss_...` do `/script-sync-api/enroll` trả về một lần. Device token **chỉ** gọi được `GET /jobs`, `GET /status`, `GET /pull`, `POST /report` trong phạm vi scope của device (scope rỗng = tất cả job như cũ); mọi endpoint khác (kể cả `export`, `import`, `history`, `rollback`, `merge`, `drift`, `validate`, `device/scope`) trả `403 FORBIDDEN`.

`POST /script-sync-api/enroll` cố ý không cần xác thực; mã enrollment một lần chính là credential. Các endpoint khác không cho anonymous; request không có session/Basic admin và không có device header hợp lệ giữ nguyên response `403` của Jenkins. Admin thắng khi cả hai cùng có mặt.

**Auth matrix:**

| Endpoint | Method | Admin | Device token |
|---|---|---|---|
| `/jobs` | GET | Có | Có (lọc theo scope; user item-scoped thấy job có `Item.READ`) |
| `/status` | GET | Có | Có (trong scope; user item-scoped cần `Item.READ`) |
| `/pull` | GET | Có | Có (trong scope; user item-scoped cần `Item.READ`) |
| `/report` | POST | Có | Có (trong scope; user item-scoped cần `Item.CONFIGURE`) |
| `/enroll` | POST | Mã enrollment một lần (không cần auth admin/device) | – |
| `/export` | GET | Có | `403 FORBIDDEN` |
| `/import` | POST | Có | `403 FORBIDDEN` |
| `/history` | GET | Có | `403 FORBIDDEN` |
| `/rollback` | POST | Có | `403 FORBIDDEN` |
| `/push` | POST | Có | User item-scoped cần `Item.CONFIGURE`; device `403 FORBIDDEN` |
| `/validate` | POST | Có | User item-scoped cần `Item.CONFIGURE` + `jobFullName`; device `403 FORBIDDEN` |
| `/merge` | GET/POST | Có | `403 FORBIDDEN` |
| `/drift` | GET/POST | Có | `403 FORBIDDEN` |
| `/device/scope` | POST | Có | `403 FORBIDDEN` |
| `/dismiss` | POST | Có | `403 FORBIDDEN` |
| `/revoke` | POST | Có | `403 FORBIDDEN` |

Dashboard và các form của nó (generate code, revoke, prune, push, dismiss, history settings, rollback) chỉ dành cho admin (`ADMINISTER`) và luôn dùng CSRF crumb.

| Endpoint | Method | Auth | Body / Query | Trả về |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Admin hoặc device | – | danh sách job + `scriptHash`, `definitionType`, `actionableChanges`, số `pendingChanges` actionable |
| `/script-sync-api/status?job=X` | GET | Admin hoặc device | query `job` | hash, `definitionType`, số change actionable và mảng `actionableChanges` của 1 job |
| `/script-sync-api/pull?job=X` | GET | Admin hoặc device | query `job` | script hiện tại của job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | Admin, user item-scoped (`CONFIGURE`), hoặc device trong scope | JSON `{jobFullName, script, localPath?, note?, branch?, commitSha?, pullRequestUrl?}` | `REPORTED`/`UNCHANGED` + unified diff và metadata Git; report từ device có `reportedBy` = `device:<tên>` |
| `/script-sync-api/enroll` | POST | Mã một lần (mang scope admin chọn khi tạo mã) | JSON `{code, deviceName}` | `200 ENROLLED` kèm `deviceId`, `deviceName`, `token`, `createdAt`, `scopes`; token chỉ hiện một lần |
| `/script-sync-api/revoke` | POST | Chỉ admin | JSON `{deviceId}` | `REVOKED` kèm `alreadyRevoked`, hoặc `404 DEVICE_NOT_FOUND` |
| `/script-sync-api/push` | POST | Admin hoặc user item-scoped (`CONFIGURE`) | JSON `{id}` hoặc `{jobFullName, script, baseHash?}`, query tùy chọn `skipValidation=true` | `APPLIED`/`STALE`/`UNCHANGED`/`VALIDATION_FAILED`, hoặc `409 CONFLICT` kèm `currentHash`/`expectedBaseHash` nếu `baseHash` stale; device token nhận `403 FORBIDDEN` |
| `/script-sync-api/dismiss` | POST | Chỉ admin | JSON `{id}` | `DISMISSED`; device token nhận `403 FORBIDDEN` |
| `/script-sync-api/export` | GET | Chỉ admin | query `limit=1..100` (mặc định 25), `cursor` | trang job inline + `nextCursor`, `totalInline`, `unsupported`; device token nhận `403 FORBIDDEN` |
| `/script-sync-api/import` | POST | Chỉ admin | JSON `{jobFullName, script, createMissing?, dryRun?}`, query tùy chọn `skipValidation=true` | `DRY_RUN`/`APPLIED`/`UNCHANGED`/`SKIPPED`/`UNSUPPORTED` (`409`)/`VALIDATION_FAILED` (`422`); device token nhận `403 FORBIDDEN` |
| `/script-sync-api/history?job=X` | GET | Chỉ admin | query `job` | metadata job + mảng `versions` (không có nội dung script); device token nhận `403 FORBIDDEN` |
| `/script-sync-api/rollback` | POST | Chỉ admin | JSON `{versionId, jobFullName}`, query tùy chọn `skipValidation=true` | `APPLIED` (tạo version nguồn `rollback`) hoặc `UNCHANGED`/lỗi; device token nhận `403 FORBIDDEN` |
| `/script-sync-api/validate` | POST | Admin hoặc user item-scoped (`CONFIGURE` + `jobFullName`) | JSON `{script, jobFullName?}` | `{status, valid, declarative, errors}`; `422 VALIDATION_FAILED` hoặc `403 FORBIDDEN`; không sửa job |
| `/script-sync-api/merge?id=X` | GET | Chỉ admin | query `id` | preview 3-way: `baseHash`, `localHash`, `remoteHash`, `baseMatchesRemote`, `localMatchesRemote`, `conflictCount`, `conflicts` (`index`, `baseStartLine`, `baseEndLine`, `base`, `local`, `remote`), `merged`, `mergedHash` |
| `/script-sync-api/merge` | POST | Chỉ admin | JSON `{id, resolutions}`, query tùy chọn `skipValidation=true` | `APPLIED` (history source `merge`), `UNCHANGED` (merged trùng remote, change vẫn chuyển `APPLIED`), `409 NOT_ACTIONABLE`, `422 VALIDATION_FAILED`, hoặc lỗi khác |
| `/script-sync-api/drift` | GET | Chỉ admin | – | `{status, lastCheckedAt, intervalMinutes, unacknowledged, alerts[]}` |
| `/script-sync-api/drift` | POST | Chỉ admin | JSON `{action, alertId?, intervalMinutes?}` với `action` là `check`, `snapshot`, `ack`, hoặc `settings` | check/snapshot: `{status, checkedAt, jobCount, driftCount, snapshotCount, snapshot, drifts[], snapshottedJobs[], modified}`; ack: `ACKNOWLEDGED`; settings: `{status, driftCheckIntervalMinutes}` |
| `/script-sync-api/device/scope` (và `/deviceScope`) | POST | Chỉ admin | JSON `{deviceId, scopes}` (chuỗi phân tách dấu phẩy hoặc mảng; rỗng = tất cả job) | trả device đã cập nhật scope, hoặc `404 DEVICE_NOT_FOUND` / `400 BAD_REQUEST` |

Lưu ý:

- Các endpoint thay đổi state chỉ nhận **POST** với `Content-Type: application/json`; content type khác trả `415`, gọi GET bị từ chối. Body giới hạn 2 MB (`413 TOO_LARGE`); script giới hạn 1 MB và không được rỗng/toàn khoảng trắng.
- Mã lỗi HTTP: `400 BAD_REQUEST`, `401 UNAUTHORIZED` (device token sai/bị revoke) hoặc `INVALID_CODE`, `403 FORBIDDEN` (device ngoài scope, thiếu item permission, hoặc endpoint admin-only), `404 JOB_NOT_FOUND`/`NOT_FOUND`/`DEVICE_NOT_FOUND`, `409` cho `NOT_ACTIONABLE`/`UNSUPPORTED`/`LIMIT_REACHED`/`DEVICE_LIMIT_REACHED`/`CONFLICT` (`baseHash` stale), `413 TOO_LARGE`, `422 VALIDATION_FAILED` (script không qua validate), `429 TOO_MANY_ATTEMPTS` khi throttle enrollment (kèm `Retry-After`), và `500 ERROR` cho lỗi xử lý/lưu trữ.
- Metadata Git của report: `branch` <= 200 ký tự không có control char; `commitSha` 7–64 ký tự hex; `pullRequestUrl` là URL http(s) <= 512 ký tự, không khoảng trắng/control char. Metadata sai trả `400 BAD_REQUEST`.
- Scope pattern (`ScopeMatcher`): rỗng hoặc `*` = tất cả job; tên job/folder chính xác (folder khớp cả descendant); `folder/*` con trực tiếp; `folder/**` mọi descendant; glob `*` (một segment), `**` (mọi), `?`. Tối đa 64 pattern, mỗi pattern 256 ký tự; chỉ dùng `/`, không segment rỗng, không control char.
- Mã enrollment được chuẩn hoá bằng cách trim, bỏ dấu gạch/khoảng trắng và viết hoa; phải gồm 32 ký tự Crockford Base32 (`^[0-9A-HJKMNP-TV-Z]{32}$`), hết hạn sau 15 phút, dùng một lần. 10 lần thất bại trong 60 giây trả `429` kèm `Retry-After`.
- Jenkins chỉ lưu hash SHA-256 của device token và mã enrollment. Device token bắt đầu bằng `pss_` (47 ký tự, 256 bit) và chỉ trả về một lần ở `/enroll` với `Cache-Control: no-store`.
- `scriptHash` là SHA-256 hex lowercase trên UTF-8 bytes, khớp với watcher PowerShell kể cả tiếng Việt và CRLF/LF. `localPath`/`note` được cắt bớt theo giới hạn metadata của plugin.
- API được miễn CSRF crumb vì tự xác thực mọi request và mutation chỉ nhận JSON. Form dashboard (`generateCode`, `revoke-<id>`, `prune`, `push`, `dismiss`, `saveHistorySettings`, `rollback-<versionId>`) vẫn dùng CSRF crumb.
- Không gửi token hoặc API token qua HTTP thường tới Jenkins không phải localhost.

Ví dụ:

```powershell
# Admin API token
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers

# Device token (setup.ps1 / enroll trả về một lần)
$tokenHeaders = @{ 'X-Script-Sync-Token' = '<pss_...>' }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $tokenHeaders

# Export/import/history/rollback (admin only)
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/export?limit=100' -Headers $headers
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/history?job=team/app/deploy' -Headers $headers
```

## 6. Quản lý script inline 2.1.0 (export/import, validation, history)

### 6.1 Export API

`GET /script-sync-api/export?limit=1..100&cursor=...` (chỉ admin; device token `403 FORBIDDEN`).

- `limit` mặc định `25`, hợp lệ `1..100`; ngoài khoảng hoặc không phải số trả `400 BAD_REQUEST`.
- Job inline được sắp xếp theo `jobFullName`; `cursor` là opaque base64url của job cuối trang trước.
- Response `200`:

  ```json
  {
    "jobs": [
      {
        "jobFullName": "team/app/deploy",
        "url": "https://jenkins.example.com/jenkins/job/team/job/app/job/deploy/",
        "sandbox": true,
        "scriptHash": "<sha256 hex>",
        "script": "pipeline { ... }"
      }
    ],
    "nextCursor": "<opaque or null>",
    "totalInline": 2,
    "unsupported": [
      { "jobFullName": "scm-job", "definitionType": "scm" }
    ]
  }
  ```

- `unsupported` liệt kê các `WorkflowJob` không phải inline (ví dụ `Pipeline script from SCM`, `definitionType=scm`). Freestyle/non-pipeline job không nằm trong export.
- `nextCursor` là `null` khi hết trang.

### 6.2 Import API

`POST /script-sync-api/import` với `Content-Type: application/json`, chỉ admin; query tùy chọn `?skipValidation=true` (override của admin, dùng thận trọng).

Body:

```json
{
  "jobFullName": "team/app/deploy",
  "script": "pipeline { ... }",
  "createMissing": false,
  "dryRun": false
}
```

- `jobFullName` bắt buộc, không rỗng, tối đa 512 ký tự; `script` bắt buộc, không rỗng/toàn khoảng trắng, tối đa 1 MB. Body tối đa 2 MB.
- Import **chỉ cập nhật job inline đã tồn tại**; giữ nguyên flag `sandbox` của job cũ. Job không tồn tại bị bỏ qua nếu không có `createMissing` (dry-run trả `DRY_RUN` + `action=skip`, thực chạy trả `SKIPPED`); chỉ tạo mới khi `createMissing=true`.
- Tạo job mới chỉ trong folder cha **đã tồn tại và modifiable** (`ModifiableTopLevelItemGroup`); không tự tạo folder cha. Job mới dùng `CpsFlowDefinition(..., sandbox=true)`.
- Không bao giờ ghi đè job non-pipeline hoặc job inline khác kiểu; trả `409 UNSUPPORTED` với `reason`:

| Tình huống | HTTP | status / reason |
|---|---|---|
| Job inline tồn tại, hash giống hệt | 200 | `dryRun=true`: `DRY_RUN`/`action=unchanged`; thực chạy: `UNCHANGED` |
| Job inline tồn tại, script khác | 200 | `dryRun=true`: `DRY_RUN`/`action=update`; thực chạy: `APPLIED`/`action=updated`, `historyVersionId` |
| Job không tồn tại, `createMissing=false` | 200 | `dryRun=true`: `DRY_RUN`/`action=skip` + `reason=job-not-found`; thực chạy: `SKIPPED` + `reason=job-not-found` |
| Job không tồn tại, `createMissing=true`, folder cha tồn tại | 200 | `dryRun=true`: `DRY_RUN`/`action=create`; thực chạy: `APPLIED`/`action=created` (sandbox `true`) |
| Folder cha không tồn tại | 409 | `UNSUPPORTED` + `reason=parent-folder-not-found` |
| Folder cha tồn tại nhưng không modifiable | 409 | `UNSUPPORTED` + `reason=parent-folder-not-modifiable` |
| Đích tồn tại nhưng không phải pipeline job | 409 | `UNSUPPORTED` + `reason=not-pipeline` (hoặc `job-exists-not-pipeline` khi `createMissing=true`) |
| Job pipeline nhưng không phải inline (SCM) | 409 | `UNSUPPORTED` + `reason=non-inline` |
| Script lỗi validation (và không skip) | 422 | `VALIDATION_FAILED` + mảng `errors` `{message,line,column,source}` |
| Lỗi xử lý/lưu trữ | 500 | `ERROR` |

- Import thực sự ghi history version nguồn `import`, actor là admin đã xác thực; baseline của job cũ được ghi một lần nếu chưa có; pending changes được reconcile.
- Script trong response thành công có `oldHash`/`newHash`, `sandbox`, `validationSkipped`, `historyVersionId` (với thay đổi thực tế).

### 6.3 History và rollback API

`GET /script-sync-api/history?job=team/app/deploy` (chỉ admin; device token `403 FORBIDDEN`) trả metadata, **không trả nội dung script**:

```json
{
  "jobFullName": "team/app/deploy",
  "jobExists": true,
  "definitionType": "inline",
  "versions": [
    {
      "id": "...",
      "revision": 2,
      "scriptHash": "<sha256 hex>",
      "actor": "admin",
      "timestamp": 1790000000000,
      "source": "push",
      "validationSkipped": false,
      "rollbackOfVersionId": null,
      "scriptChars": 1234
    }
  ]
}
```

- `source` là một trong `baseline`, `push`, `direct-push`, `import`, `rollback`.
- Thiếu `job` trả `400 BAD_REQUEST`; job không tồn tại và chưa có history trả `404 NOT_FOUND`; job đã bị xoá nhưng còn history trả `jobExists=false`, `definitionType="missing"` để vẫn xem được lịch sử.
- Job deleted/non-pipeline vẫn xem được history; rollback yêu cầu job còn tồn tại và inline.

`POST /script-sync-api/rollback` body `{ "versionId": "...", "jobFullName": "team/app/deploy" }`, query tùy chọn `?skipValidation=true` (chỉ admin; device token `403 FORBIDDEN`).

- `versionId` bắt buộc; `jobFullName` nếu có phải khớp job của version, nếu không trả `404 NOT_FOUND`.
- Version không tồn tại/đã bị prune trả `404 NOT_FOUND`; job đã xoá trả `404 JOB_NOT_FOUND`; job non-inline trả `409 UNSUPPORTED`.
- Nếu script hiện tại đã giống version đích: `200 UNCHANGED` (không tạo version mới).
- Ngược lại script được validate (`422 VALIDATION_FAILED` nếu lỗi), apply giữ nguyên sandbox, reconcile pending changes, rồi tạo **version mới** nguồn `rollback` với `rollbackOfVersionId` trỏ tới version đích, actor là admin hiện tại. Response `APPLIED` gồm `historyVersionId`, `newHash`, `rolledBackTo`, `validationSkipped`.

`POST /script-sync-api/push` nhận thêm `?skipValidation=true` cho cả `{id}` và `{jobFullName, script}`. `VALIDATION_FAILED` trả HTTP `422`, `ERROR` trả HTTP `500`.

### 6.4 Validation, history và retention

**Validation** chạy trước khi apply trong push, direct-push, import và rollback:

1. Groovy/CPS compile dùng cùng cơ chế trust/sandbox của `CpsFlowDefinition` (parse class, không chạy script) — lỗi có `source=groovy-cps`.
2. Nếu script là Declarative Pipeline (có top-level call `pipeline(...)` trong AST) thì gọi model validation của `pipeline-model-definition` (`Converter.scriptToPipelineDef`) — lỗi có `source=declarative`.
3. Nếu plugin `pipeline-model-definition` không có mặt, validation Declarative **fail-closed** với lỗi `source=declarative`; admin có thể override bằng `skipValidation=true` / checkbox trên dashboard / `-SkipValidation` của `import.ps1`.
4. JSON lỗi: mảng `errors` gồm `{ "message": "...", "line": 0, "column": 0, "source": "groovy-cps|declarative" }`. Script lỗi không được apply, không tạo history version, pending change vẫn ở trạng thái cũ và vẫn actionable.

**History:**

- Mỗi job có baseline ghi một lần duy nhất khi lần đầu gặp job trong report/push/direct-push/import/rollback (script gốc trên Jenkins trước thay đổi) với actor cố định `system`, source `baseline`. Report chỉ ghi baseline (nếu chưa có), **không** ghi proposed script.
- Chỉ version đã apply thành công mới được ghi (push/direct-push/import/rollback); report chưa duyệt, dismiss, stale, no-op và validation failure không thêm version applied.
- Actor của version applied luôn lấy từ admin đã xác thực; attribution không cho phép chéo actor. Version applied giữ timestamp và hash script.
- Rollback tạo version mới (không sửa/xoá version cũ) và reconcile pending changes theo script vừa apply.

**Settings** (form **Version history** trên dashboard hoặc lưu bằng form settings):

| Thiết lập | Mặc định | Phạm vi |
|---|---|---|
| `historyMaxVersionsPerJob` | 50 | 1–500 |
| `historyMaxTotalChars` | 16 MiB (16,777,216) | 1 MiB – 64 MiB |
| `historyRetentionDays` | 90 | 1–3650 |

- Giá trị ngoài phạm vi/không phải số bị từ chối và hiện banner lỗi; lưu thành công thì prune ngay.
- Prune luôn giữ version mới nhất của mỗi job; pass giới hạn tổng ký tự bảo vệ version vừa thêm; version quá hạn bị xoá.
- Dashboard: `/manage/script-sync/` (mục Version history + settings) và `/manage/script-sync/history/?job=<jobFullName>` (chọn From/To, unified + side-by-side diff, rollback có confirm và CSRF, hiển thị validation skipped / rollback of / job deleted).

### 6.5 Script export/import (admin CLI)

Script dùng Basic auth admin; token **chỉ đọc từ biến môi trường** (không truyền qua command line). Config kiểu device token (`TokenFile`) bị từ chối cho export/import.

```powershell
$env:JENKINS_API_TOKEN = '<admin-api-token>'
powershell -ExecutionPolicy Bypass -File watcher\export.ps1 `
  -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
  -ExportFolder C:\work\pipeline-scripts
powershell -ExecutionPolicy Bypass -File watcher\import.ps1 `
  -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
  -SourceFolder C:\work\pipeline-scripts -DryRun
powershell -ExecutionPolicy Bypass -File watcher\import.ps1 `
  -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
  -SourceFolder C:\work\pipeline-scripts -CreateMissing
```

- `-Config path\config.admin.sample.json`: đọc `JenkinsUrl`, `UserId`, `ApiTokenEnv` từ file JSON (mẫu trong `watcher/config.admin.sample.json`); tham số command line ghi đè giá trị trong file.
- `export.ps1`:
  - Ghi mỗi job inline ra file `.groovy` theo cấu trúc folder (`team/app/deploy` → `team\app\deploy.groovy`), kèm manifest `script-sync-export.json` chứa `entries` (`file`, `jobFullName`, `sandbox`, `scriptHash`) và `unsupported`.
  - Segment đường dẫn được encode an toàn (ký tự lạ thành `%XX`, tên quá dài/reserved như `CON` thêm `~hash`, chặn traversal ra ngoài `ExportFolder`).
  - File đã tồn tại và khác nội dung là conflict: không ghi đè, in `[conflict] ...`, exit 1; `-Force` mới ghi đè và tạo backup `*.bak-yyyyMMdd-HHmmss`.
  - Ghi file atomic qua file tạm cùng thư mục; script giữ nguyên nội dung UTF-8.
- `import.ps1`:
  - Duyệt đệ quy `SourceFolder` tìm file `.groovy`, bỏ qua reparse point/junction (cảnh báo một lần).
  - Nếu có `script-sync-export.json`, dùng mapping `file` → `jobFullName`; nếu không, tên job suy ra từ đường dẫn tương đối bỏ `.groovy` (`team/app/deploy.groovy` → `team/app/deploy`). Manifest có entry thoát ra ngoài `SourceFolder` bị từ chối.
  - `-DryRun`: chỉ gọi API với `dryRun=true`, in `[dry-run] update/create/skip ...`, không thay đổi Jenkins; exit 0 chỉ khi mọi file đều planned (không validation-failed/unsupported/error).
  - Thực chạy: in `[applied] updated/created`, `[unchanged]`, `[skip] ... (job-not-found)`; exit 0 chỉ khi mọi file đều applied hoặc unchanged (skipped-missing/unsupported/validation-failed/error → exit 1).
  - `-CreateMissing` gửi `createMissing=true`; `-SkipValidation` in cảnh báo và gửi `?skipValidation=true`. Job mới luôn sandbox `true`; job cũ giữ sandbox.
  - Script không in đầy đủ nội dung script, không ghi token ra log/file.
- Script phụ thuộc `watcher/script-sync-cli.ps1` (cùng thư mục); cần Windows PowerShell 5.1+.

### 6.6 Nâng cấp và tương thích

- Watcher 2.0.0/2.1.0 và các script export/import hiện có tiếp tục hoạt động với plugin 2.2.0; các endpoint cũ giữ contract (thêm field tùy chọn, `baseHash` tùy chọn).
- Plugin XML 2.0.0/2.1.0 tự dùng default cho field mới: `scopes` rỗng = tất cả job như cũ, chưa có drift alert/interval, pending change chưa có metadata Git (null); dữ liệu changes/devices/history cũ được giữ nguyên.
- `pipeline-model-definition` là dependency chỉ dùng cho validation Declarative (không bắt buộc khi load plugin); thiếu plugin thì validation Declarative fail-closed, có thể override bằng admin.
- `dist/` giữ đủ `pipeline-script-sync-1.0.0.hpi`, `pipeline-script-sync-2.0.0.hpi`, `pipeline-script-sync-2.1.0.hpi`, `pipeline-script-sync-2.2.0.hpi` và `pipeline-script-sync-2.3.0.hpi`.

## 7. Phase C 2.2.0 — CLI đa nền tảng, scope, Git/PR, 3-way merge, drift, CI

### 7.1 CLI Node.js đa nền tảng

`cli/scriptsync.js` chạy trên Node.js >= 18 (không dependency), dùng được trên Windows/macOS/Linux. Chạy trực tiếp `node cli/scriptsync.js ...` hoặc wrapper `cli/bin/scriptsync` (POSIX) / `cli/bin/scriptsync.cmd` (Windows). Copy `cli/scriptsync.config.example.json` thành `.scriptsync.json` (hoặc truyền `--config <path>` / đặt `SCRIPTSYNC_CONFIG`).

| Field config | Ý nghĩa |
|---|---|
| `jenkinsUrl` | URL gốc Jenkins, gồm context path (ví dụ `http://localhost:8080/jenkins`). |
| `userId` | User Jenkins cho Basic auth (admin hoặc user item-scoped). Có thể bỏ nếu chỉ dùng device token. |
| `apiTokenEnv` | Tên biến môi trường chứa API token Jenkins (mặc định `JENKINS_API_TOKEN`). Không bao giờ để token thô trong config. |
| `tokenEnv` / `tokenFile` | Nguồn device token: tên biến môi trường hoặc file token riêng (mặc định `.scriptsync/token`, ghi quyền `0600` nếu hệ điều hành hỗ trợ). |
| `stateDir` / `stateFile` | Nơi lưu `state.json` (hash lần sync trước) và `locks/` (mặc định `.scriptsync`). |
| `jobs` | Map đường dẫn local → tên job Jenkins đầy đủ. Đường dẫn tương đối tính từ thư mục config. |
| `pollIntervalMs` / `lockStaleMs` | Chu kỳ poll của `watch` (mặc định 5000 ms) và thời hạn lock stale (mặc định 300000 ms). |

Luồng cơ bản:

```bash
node cli/scriptsync.js init --url http://localhost:8080/jenkins --user admin \
  --api-token-env JENKINS_API_TOKEN
node cli/scriptsync.js enroll --code ABCD-EFGH-... --device-name WORKSTATION-01

node cli/scriptsync.js jobs
node cli/scriptsync.js status --job team/deploy
node cli/scriptsync.js pull --job team/deploy
node cli/scriptsync.js diff --job team/deploy
node cli/scriptsync.js push --job team/deploy
node cli/scriptsync.js report --job team/deploy --note "review me" \
  --branch feature/demo --commit-sha 0123456789abcdef --pr-url https://github.com/acme/repo/pull/42
node cli/scriptsync.js validate --job team/deploy
node cli/scriptsync.js history --job team/deploy
node cli/scriptsync.js watch --once
```

- `init` ghi config không chứa token (`--force` ghi đè; `--jobs-file` nạp map `jobs`). Nếu truyền `--code`/`--device-name` thì enroll luôn. `enroll` POST `{code, deviceName}` tới `/enroll`, ghi token trả về vào `tokenFile` (`0600` trên POSIX), không ghi vào config; mã sai không ghi đè token cũ.
- `pull` bỏ qua file đã sửa và trả mã 2. File sạch vẫn đồng bộ. Dùng `--out <file>` để tải bản xem trước của một job mà không cập nhật mốc đồng bộ. `push` gửi `baseHash` lấy từ state (hoặc `--base-hash`); nếu Jenkins đã đổi từ lúc quan sát hash, server trả `CONFLICT` (exit 2) và không sửa job. `--no-base-hash` tắt kiểm tra; `--skip-validation` là override admin.
- `diff` in unified diff local → Jenkins, exit `2` khi có khác biệt (`--check` tương đương, `--json` cho output máy đọc). File local chưa tồn tại được diff như rỗng.
- `report` gửi nội dung file local kèm `--note`, `--branch`, `--commit-sha`, `--pr-url` nếu có.
- `watch --cycles N` trả mã 1 nếu có vòng lỗi, 2 nếu chỉ gặp xung đột, 0 khi thành công. Với Jenkins plugin 2.3.0, `ifHash` giúp bỏ qua nội dung script không đổi. Watch tải về nếu thiếu file. Khi đã có mốc, Watch tải bản Jenkins nếu chỉ Jenkins thay đổi, push kèm `baseHash` nếu chỉ local thay đổi và gửi report nếu cả hai cùng thay đổi. Khóa thư mục `<stateDir>/locks/<name>.lock` tuần tự hóa chu kỳ và tự hết hạn khóa stale (`lockStaleMs`); `--once` chạy một chu kỳ, `--cycles N` giới hạn vòng lặp, `--dry-run` chỉ in hành động dự kiến không ghi file/state.
- `git-review` checkout/tạo `--branch`, commit file được map với `--message`, tùy chọn push (`--remote`, bỏ qua bằng `--no-push`), rồi report kèm branch, commit SHA và PR URL nếu có.
- `export` phân trang `/export` (mặc định `--limit 100`, hoặc `--out <file>`) thành `{jobs, totalInline, unsupported}`. `import` gửi từng job tới `/import` (`--create-missing`, `--dry-run`, `--skip-validation`).
- `merge --id <changeId>` xem preview 3-way và exit 2 khi còn conflict; `--resolve local,remote` (hoặc `--apply` khi tự merge không conflict) gửi resolutions để apply.
- `drift` xem alert và exit 2 khi còn drift chưa ack; `drift --check` chạy kiểm tra và exit 2 khi phát hiện drift; `drift --ack <id>` (hoặc `--ack` để ack tất cả) ack; `drift --interval <minutes>` đổi chu kỳ kiểm tra (1–1440). `snapshot` ghi snapshot version cho mọi job inline.
- Exit code ổn định cho CI: `0` thành công, `1` lỗi request/usage/validation, `2` có drift/conflict/diff. Lỗi in ra stderr dạng `scriptsync: <message>`.
- Chạy test CLI: `node --test cli/tests/scriptsync.test.js` (dùng mock HTTP server cục bộ, không cần Jenkins thật).

### 7.2 VS Code extension 2.2.0

`vscode-extension/` là wrapper `child_process` mỏng gọi `cli/scriptsync.js`, không dependency npm. Load như unpacked extension, cấu hình `scriptSync.cliPath` (mặc định `node`), `scriptSync.cliScript` (mặc định `cli/scriptsync.js`), `scriptSync.configPath` (mặc định `.scriptsync.json`), và tùy chọn `scriptSync.job`. Command: **Script Sync: Pull**, **Push**, **Diff**, **Diff Preview** (`vscode.diff` giữa file local và script Jenkins tải về file tạm), **Report Change**, **Status**. Push conflict hiện cảnh báo, không ghi đè.

### 7.3 Scope device và user item-scoped

- **Scope device:** khi tạo enrollment code trong dashboard (hoặc form/API enroll), nhập scope phân tách dấu phẩy; bảng device trong dashboard hiển thị scope và cho admin sửa sau (`POST /script-sync-api/device/scope` hoặc form `saveDeviceScope`). Pattern: rỗng/`*` = tất cả job; `folder` = job chính xác hoặc mọi descendant; `folder/*` = con trực tiếp; `folder/**` = mọi descendant; glob `*` (một segment), `**` (mọi), `?`. Giới hạn 64 pattern, 256 ký tự mỗi pattern, chỉ dùng `/`. `status`/`pull` ngoài scope trả `403 FORBIDDEN`; `jobs` lọc bỏ job ngoài scope; `report` ngoài scope trả `FORBIDDEN`.
- **User Jenkins item-scoped:** user không có `ADMINISTER` gọi được `jobs`/`status`/`pull` khi có `Item.READ` trên job, và `report`/`push`/`validate` (kèm `jobFullName`) khi có `Item.CONFIGURE`. Mọi thao tác admin-only toàn cục vẫn yêu cầu `ADMINISTER`.

### 7.4 Git/PR review metadata

`POST /report` nhận thêm `branch` (<= 200 ký tự, không control char), `commitSha` (7–64 ký tự hex), `pullRequestUrl` (http(s), <= 512 ký tự). Response và dashboard (list + detail) hiển thị các field này; dashboard link tới PR. Team dùng Git có thể chạy `git-review`, review/approve qua PR flow hiện có rồi push vào Jenkins; team không dùng Git vẫn dùng dashboard nội bộ.

### 7.5 3-way merge trên web

- `GET /script-sync-api/merge?id=<changeId>` (admin) trả preview: `base` (`oldScript`), `local` (`proposedScript`), `remote` (script Jenkins hiện tại), `baseMatchesRemote`, `localMatchesRemote`, `conflictCount`, `conflicts` (`index`, `baseStartLine`, `baseEndLine`, `base`/`local`/`remote` dạng mảng dòng), `merged`, các hash.
- Trang change detail hiển thị mục 3-way khi base khác remote; admin chọn `local`, `remote`, `both` (local rồi remote), hoặc `base` cho từng conflict và bấm **Resolve and apply** (CSRF).
- `POST /script-sync-api/merge` body `{id, resolutions}`: validate script merged, apply, chuyển change sang `APPLIED`, reconcile pending changes, ghi history version nguồn `merge` (actor admin hiện tại). Nếu script merged trùng script remote hiện tại: change vẫn `APPLIED` nhưng response `UNCHANGED` và không thêm history version. `resolutions` phải có đúng một phần tử mỗi conflict; thiếu/sai trả `400 BAD_REQUEST`. Stale push giữ `oldScript` làm base gốc để merge preview có nghĩa.

### 7.6 Snapshot định kỳ và drift

- Dashboard có mục **Snapshots and drift**: số alert chưa ack, lần kiểm tra cuối, chu kỳ (1–1440 phút, mặc định 15), nút **Check drift now**, **Snapshot now**, bảng alert với **Acknowledge**.
- `GET /script-sync-api/drift`: `{status, lastCheckedAt, intervalMinutes, unacknowledged, alerts[]}`.
- `POST /script-sync-api/drift`: `{action: "check"}` hoặc `"snapshot"` quét mọi job inline; `{action: "ack", alertId}` ack alert; `{action: "settings", intervalMinutes}` đổi chu kỳ.
- Lần đầu thấy job luôn ghi baseline `snapshot` để lần check sau phát hiện drift. Khi hash hiện tại khác version mới nhất: tạo alert (dedupe theo job + actualHash khi chưa ack, tối đa 500 alert); nếu `snapshot` thì ghi thêm version nguồn `snapshot`. Task định kỳ (`AsyncPeriodicWork`) chạy mỗi phút và thực thi khi đã qua `driftCheckIntervalMinutes` kể từ lần check lưu trong plugin XML.

### 7.7 Tích hợp CI và đồng thời

- `POST /script-sync-api/validate` body `{script, jobFullName?}` chỉ validate, không sửa job; admin gọi không cần `jobFullName`, user item-scoped phải có `jobFullName`.
- Direct push `{jobFullName, script, baseHash?}` trả `409 CONFLICT` kèm `currentHash`/`expectedBaseHash` nếu `baseHash` stale, không sửa job. `baseHash` khớp hoặc bỏ trống thì push bình thường.
- CI dùng `diff --check`/`diff`, `drift`/`drift --check`, `merge` preview: exit `2` khi có khác biệt/conflict/drift; exit `1` cho lỗi request/usage/validation.
- `watch` và CLI dùng lock thư mục theo workspace; server dùng optimistic concurrency (`baseHash`) để tránh ghi đè giữa nhiều workspace/agent.
- Test Java Phase C: `ScopeMatcherTest`, `MergeServiceTest`, `PhaseCScopeAuthorizationTest`, `PhaseCWorkflowTest`; UI test `SyncDashboardSetupUiTest` có kiểm tra scope/merge/drift/metadata.

### 7.8 Kiểm tra thủ công còn pending (2.2.0)

Các mục sau **chưa chạy thật** trong môi trường Jenkins/Windows/browser/VS Code thật và phải giữ trạng thái pending cho tới khi thực sự chạy:

- Phase A Task 29 (16 kiểm tra thủ công trên Windows PowerShell 5.1 + Jenkins dev `mvn hpi:run`).
- Phase B Task 17 (checklist thủ công trên Jenkins thật).
- Phase C: scope device trên Jenkins thật (jobs/status/pull/report trong/ngoài scope, sửa scope trong dashboard), user item-scoped với matrix/role authorization thật, periodic drift task chạy theo phút, 3-way merge UI trên browser thật, VS Code extension trong host VS Code thật, CLI chạy thật trên Windows/macOS/Linux với Jenkins thật, `git-review` với remote/PR thật.

## 8. Gợi ý trải nghiệm VS Code (giải gốc rễ "không có gợi ý")

Cài 2 extension trong VS Code:

- **Jenkins CI** (`valeryjanush.src-jenkins-ci`) — hoàn thiện cú pháp, snippet pipeline.
- **Groovy Lint** (hoặc **Groovy** extension) — highlight + lint Groovy.

Kết hợp với `code --diff` từ watcher khi có conflict → trải nghiệm gần như edit script ngay trong VS Code có gợi ý.

## 9. Khắc phục sự cố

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
| Push/import báo `VALIDATION_FAILED` (`422`) | Script lỗi Groovy/CPS hoặc Declarative. Xem `errors` (line/column/source), sửa script rồi thử lại; hoặc admin dùng override `skipValidation=true` / checkbox **Skip script validation** / `-SkipValidation`. |
| Validation Declarative báo plugin unavailable | Cài plugin `pipeline-model-definition` trên Jenkins (hoặc dùng override của admin nếu chấp nhận rủi ro). Validation fail-closed khi thiếu plugin. |
| `export.ps1` báo conflict, exit 1 | File local khác script Jenkins. Xem diff, tự xử lý rồi chạy lại, hoặc dùng `-Force` (tạo backup `.bak-*` trước khi ghi đè). |
| `import.ps1` exit 1 khi có `[skip] ... (job-not-found)` | Job local chưa tồn tại trên Jenkins. Tạo job trước hoặc dùng `-CreateMissing` (chỉ tạo trong folder cha đã tồn tại). |
| `import.ps1` báo `parent-folder-not-found` (`409`) | Folder cha của job chưa có trên Jenkins; plugin không tự tạo folder. Tạo folder trước rồi import lại. |
| `export.ps1`/`import.ps1` báo device-token config không hỗ trợ | Script admin cần `UserId` + `JENKINS_API_TOKEN` (admin Basic auth), không dùng `TokenFile`/device token. Dùng `config.admin.sample.json`. |
| `export.ps1`/`import.ps1` báo thiếu biến môi trường token | Set `JENKINS_API_TOKEN` trong terminal hiện tại (hoặc biến nêu trong `ApiTokenEnv`); token không bao giờ truyền qua command line. |
| History trống sau khi report | Report chỉ ghi baseline (`system`, `baseline`) một lần cho job; script đề xuất chưa được duyệt không vào history. History applied chỉ xuất hiện sau push/direct-push/import/rollback thành công. |
| Rollback báo job deleted hoặc `JOB_NOT_FOUND` | Job đã bị xoá; history vẫn xem được nhưng rollback yêu cầu job còn tồn tại và inline. Tạo lại job rồi rollback. |
| Rollback báo `422 VALIDATION_FAILED` | Version cũ không còn hợp lệ theo validator hiện tại (ví dụ thiếu Declarative plugin). Dùng override `skipValidation` nếu là admin và đã kiểm tra script. |
| Settings history báo ngoài phạm vi | Nhập trong khoảng: versions/job 1–500, tổng ký tự 1–64 MiB, retention 1–3650 ngày. |
| CLI báo `config not found` | Chạy `scriptsync init --url ...` hoặc truyền `--config <path>` / đặt `SCRIPTSYNC_CONFIG`. |
| CLI `push` trả `CONFLICT` (exit 2) | Jenkins đã đổi sau lần CLI quan sát `baseHash`. Chạy `pull`/`diff`/`merge`, xử lý rồi push lại; `--base-hash` ghi đè rõ ràng, `--no-base-hash` tắt kiểm tra. |
| CLI `watch --once` trả `LOCKED` | Chu kỳ CLI/watcher khác đang giữ `<stateDir>/locks/<name>.lock`. Chờ hoặc tăng `lockStaleMs`; lock stale (kể cả PID local đã chết) tự hết hạn. |
| CLI exit 2 trong CI | Đúng dự kiến khi `diff`/`diff --check` thấy khác biệt, `drift`/`drift --check` thấy drift, hoặc `push`/`import`/`merge` có conflict. Exit 1 là lỗi request/usage/validation. |
| Device nhận `403 FORBIDDEN` với một job | Scope device không khớp job. Sửa scope trong bảng device dashboard hoặc tạo mã enrollment với pattern đúng; scope rỗng = tất cả job. |
| User non-admin nhận `403 FORBIDDEN` | Cấp `Item.READ` (đọc/pull) hoặc `Item.CONFIGURE` (report/push/validate) trên job/folder qua Jenkins matrix/role authorization; endpoint admin-only vẫn cần `ADMINISTER`. |
| Merge preview có conflict nhưng apply lỗi | Phải gửi đúng một resolution mỗi conflict (`--resolve local,remote,...` hoặc radio từng conflict trên dashboard); `422 VALIDATION_FAILED` trả lỗi và không apply. |
| Có drift alert sau khi sửa job trực tiếp trên Jenkins UI | Đúng thiết kế: sửa ngoài report/push/import/rollback/merge bị gắn cờ. Review job, ack alert, và dùng `snapshot`/history để cập nhật baseline. |
| Lệnh VS Code báo `CLI not found` | Set `scriptSync.cliScript` (hoặc `scriptSync.cliPath` tới wrapper) tương đối theo workspace folder; extension gọi `node cli/scriptsync.js`. |
| `java`/`mvn` not found khi build | Cài JDK 17+ và Maven 3.9+, hoặc set `JAVA_HOME`/`MAVEN_HOME`; `build.ps1` chỉ tự load `%USERPROFILE%\tools\env.ps1` nếu máy bạn có file helper đó. |
| Maven OOM khi build | paging file nhỏ + RAM ít: dùng `-DforkCount=0` khi chạy test, và `-XX:+UseSerialGC`. |

## 10. Cấu trúc code (tham khảo nhanh)

- `PluginImpl` — lưu change, device và mã enrollment đang hoạt động vào `plugins/pipeline-script-sync.xml` (XStream), gom save theo từng nghiệp vụ, giới hạn dung lượng.
- `PendingChange` / `ChangeStatus` — model + vòng đời `PENDING → APPLIED | DISMISSED | STALE`.
- `SyncDevice` / `EnrollmentCode` — metadata device (hash token, revoke) và mã một lần (hash mã, hạn, đã dùng); không lưu secret thô.
- `SyncActor` — principal admin hoặc device truyền vào `SyncService`.
- `SyncAuthService` — tạo mã enrollment, băm, enroll, xác thực device, revoke, throttle thất bại và dọn dữ liệu.
- `ScriptSyncCrumbExclusion` — miễn CSRF crumb cho `/script-sync-api/*`.
- `DiffService` — unified + side-by-side diff (`java-diff-utils`); segment văn bản thô được Jelly escape đúng một lần.
- `ScriptValidator` — Groovy/CPS compile + Declarative validation (reflection tới `CpsGroovyShellFactory`/`Converter.scriptToPipelineDef`), fail-closed khi thiếu `pipeline-model-definition`.
- `ScopeMatcher` — parse/validate/match/display scope job/folder cho device và enrollment code; `SyncPermissions` — kiểm tra `Item.READ`/`Item.CONFIGURE` cho user Jenkins non-admin và scope cho device.
- `MergeService` — 3-way diff3 theo dòng, sinh conflict block và render `local`/`remote`/`both`/`base`.
- `DriftAlert` + periodic work — alert drift lưu bền và task định kỳ quét snapshot/drift theo interval.
- `ScriptVersion` — model history từng job (id, revision, script, hash, actor, timestamp, source gồm `baseline`/`push`/`direct-push`/`import`/`rollback`/`merge`/`snapshot`, validationSkipped, rollbackOfVersionId, scriptChars).
- `SyncService` — nghiệp vụ: report actor-aware (kèm metadata Git), push/pushScript/dismiss có scope, export/import, history/rollback/settings, merge preview/resolve, validate, drift check/ack/settings/snapshot, serialize mutation, validate, audit log, hash SHA-256, kiểm tra optimistic `baseHash`, history store/prune.
- `ScriptSyncApi` — REST `UnprotectedRootAction` tại `/script-sync-api/*`; xác thực admin/item-scoped/device, phân quyền endpoint (device chỉ `jobs/status/pull/report` trong scope), mutation chỉ POST, validate JSON/kích thước, `enroll`, `revoke`, `device/scope`, `export`, `import`, `history`, `rollback`, `validate`, `merge`, `drift`; map status → HTTP (`409`, `422`, `500`, ...).
- `SyncDashboard` (ManagementLink) — trang tại `/manage/script-sync/` với enrollment (scope), trang mã một lần, bảng device/revoke/sửa scope, filter, prune, diff chi tiết + metadata Git + resolve 3-way, push/dismiss, mục Snapshots & drift (check/snapshot/ack/settings), mục Version history + settings; trang `/manage/script-sync/history/?job=...` với diff/compare và rollback form (CSRF + confirm). Trang generated code hiển thị scope job.
- `SyncBannerDecorator` (PageDecorator) — banner toàn trang, chỉ hiển thị cho admin.
- `SyncActionFactory` + `SyncBadgeAction` — link "Script Sync (n)" trên từng job, chỉ đếm change actionable.
- `watcher/setup.ps1` — wizard đăng ký thiết bị trên Windows (token DPAPI, backup config, kiểm tra kết nối).
- `watcher/watcher.ps1` — FileSystemWatcher + máy trạng thái 2 chiều có lưu state (report/pull/conflict/dismiss), xác thực device token hoặc legacy Basic, mapping đệ quy, lần chạy đầu an toàn; version 2.1.0 (vẫn tương thích 2.2.0).
- `watcher/script-sync-cli.ps1` — helper dùng chung cho admin CLI: resolve config/tham số, Basic auth từ biến môi trường, HTTP JSON, ghi file atomic.
- `watcher/export.ps1` / `watcher/import.ps1` — export/import job inline (manifest, safe path, conflict/backup, dry-run, createMissing, skipValidation); `watcher/tests/` chứa parse check và simulation harness.
- `cli/scriptsync.js` + `cli/bin/*` + `cli/tests/scriptsync.test.js` — CLI Node.js đa nền tảng (helper config/token/lock/state/diff, mọi lệnh, test với mock HTTP server).
- `vscode-extension/` — wrapper lệnh VS Code mỏng gọi CLI (`vscode.diff` preview).
- `build.ps1` / `build.bat` — build một lệnh, xuất artifact `.hpi` có version trong `target/` và `dist/`.

## 11. Trạng thái kiểm chứng 2.3.0

Đã chạy tự động: full Maven test suite (144 test, 0 failure/error, 1 skip có sẵn), Node CLI mock-server suite (`node --test cli/tests/scriptsync.test.js`, 10 test), `node --check` cho CLI và VS Code extension, parse/simulation harness PowerShell của `watcher/`.

Chưa chạy thật, giữ pending: Phase A Task 29, Phase B Task 17, và các mục Phase C ở mục 7.8 (Jenkins thật, browser thật, Windows PowerShell 5.1 thật, VS Code host thật, CLI thật trên từng OS).
