# Mika Dev OTA：双入口、单一原子版本

## 边界

- 现有固定 OTA 入口保留：`${MIKA_CLOUD_API_ORIGIN}/api/v1/app/latest`。
- 第二个公网入口走现有 Relay origin：`${MIKA_CLOUD_DIRECT_ORIGIN}/mika-relay/ota/latest.json`。8091 上的同名路径不在已有 Caddy 路由中，返回 404 不属于第二入口。无需改变 Caddy 配置、443 或 Funnel。
- 两个入口的 `versionCode`、`sha256`、`size`、`apk_download_url` 必须逐字段一致。兼容既有 APK 下载地址。历史 v81/v82 文件不参与此布局。
- 唯一可变的发布指针为 `/mika-relay/ota/current`。每代的 APK 与清单落在 `releases/<versionCode>-<sha256>/`；相同目录不可被写成不同内容。Relay 读一次指针，再用捕获的同一代目录读取清单和 APK，不在同个请求中混读。
- 固定公网目录中的现行清单与固定 APK 名均为指向 `current` 下相应文件的链接。只有文件内容、大小、摘要、设备同签检查与前置权限均满足，才执行同文件系统的符号链接原子替换。下载与清单之间恰遇切换时，客户端必须重新读清单并验证下载摘要，不能继续使用旧下载与新摘要的组合。

## 首次初始化

先完成 Relay 全量测试、SQLite 在线备份、版本替换、活跃任务与数据库校验。基线 VC88 必须从现网 APK 核实签名、摘要、版本、大小。

1. 完整记录现网静态两个文件的摘要、所有者、模式和链路；校验均为普通文件。确认 Relay 目录不是软链接、两个旧目录权限仍在，只变更本次 OTA 数据路径。不得访问或修改 SQLite 权限。
2. 在 OTA 目录内准备仅供发布账号写入的 `releases` 和 `.promotion.lock`。Caddy 对 OTA 根目录和 releases 父目录仅需要遍历，不需要列目录或写权；每代目录仅遍历，清单与该 APK 只读。Relay 保留已有权限。任何 ACL 更改限于本次 OTA 树和指定账户，不改服务配置。
3. 由已有受控发布账号调用 `companions/relay/ops/dev_ota_pointer.py ... bootstrap --expected-sha <实测 VC88_SHA>`。先完整暂存现行 VC88，并验证实际字节后才切换链接；旧文件在同一静态目录中以硬链接留存。未有完整结果时，不运行 VC89 发布。
4. 用 `verify_dev_ota.py` 从外部公网检查两个清单对现行 VC88 的四个字段一致，核对固定路径下载完整摘要；Relay 读通兼容版本后再触发 Dev 构建。

## 构建与推广

- 公开源码和 GitHub 公共 APK 不嵌入原有运营地址；公开仓库的 Dev OTA 推广会在 SSH 前明确停止，不会切换旧安装机使用的生产指针。
- 自用覆盖包保留原签名、包名和运营地址：用 gitignored 的 `local.properties`、Gradle 属性或环境变量注入。三个新端点取第一个非空值，优先级是 Gradle 属性 → 本地文件 → 环境变量。现有 `mika.vps.update.base` 行为不变。新端点是纯 HTTPS origin（带端口时保留端口，不带 API 路径）。编译后的自用 APK 可被反编译，不要上传到公开发行页或公共 CI。

| 配置用途 | Gradle / local.properties | 环境变量；同名私有 Dev OTA Secrets |
| --- | --- | --- |
| Cloud API 和旧 OTA 主入口 | `mika.cloud.apiOrigin` | `MIKA_CLOUD_API_ORIGIN` |
| 注册、公告资源和 OTA 镜像 | `mika.cloud.directOrigin` | `MIKA_CLOUD_DIRECT_ORIGIN` |
| MCP 远控网关预填值 | `mika.mcp.relayOrigin` | `MIKA_MCP_RELAY_ORIGIN` |
| 现有可选更新页 | `mika.vps.update.base` | `MIKA_VPS_UPDATE_BASE` |

公网源码扫描由 `Sensitive address scan` 在 push / pull request 上检查。公开仓的分支规则需将该检查设为必过；可先运行 `python3 -B tools/ci/scan_public_addresses.py` 本地检查，输出仅有路径、行号和原因。

默认端点使用保留的 `.invalid`，未配置的公共构建不连接私人服务。已存的 Relay 配对地址继续优先，数据和密钥均不迁移；更新前请先用私有配置同签构建验证原端点。将私有仓库转公开前，应先处理旧 CI 构件、日志、Git 历史与已经发出的 APK；此改动不重写历史。

`.github/workflows/dev-ota.yml` 只允许目标分支，要求已经上线的 Relay SHA-256。申请推广时，在签名构建前、推广前分别通过已固定主机身份的非 root SSH 账户执行只读 `tools/ci/verify_live_relay.py`。检查 active、同一启动代次与 PID、内存上限和峰值均 ≤64 MiB，并从 `/proc/<MainPID>/exe` 核对在跑文件和磁盘同一 inode、独立实物 SHA-256、Go 内嵌 Mika Relay 包路径、Linux amd64、完整 Git revision 与当前 GITHUB_SHA 严格相等、工作树未修改。只接受 Linux amd64 Go 1.18+ 内联 buildinfo 格式；不外传可执行文件。无权限、无相应系统字段、代次改变、SSH 零退出但无匹配回执均失败，不自动提权、重启或修改任何权限。固定 VC88 签名指纹必须同时匹配仓库保护值、既有秘密配置和实际 APK；没有可信签名不创建临时签名。

必须先完成机主要求的全量修复和复核，再显式传入递增版本号。只编译可用 `publish=false`，不读取部署地址、不要求 Relay 已上线；同时设置 `publish=true` 和 `release_status=DEV_OTA_READY` 才能推广，默认 `HOLD`，该选择不代表机主已签收或授权变更。推广时还验证现有两个公网入口的基线、已部署 Relay 再核、同签名 APK 重读、版本单调递增、服务器上的暂存 SHA，以及上一代回滚包的完整 SHA。推广后先从两个公网入口复核四个字段，然后从固定 HTTPS URL 流式下载并核对完整字节数与 SHA-256，不跟随重定向。失败只允许将仍然指向本次候选的指针回切至上一代；不覆盖其他并发推进，不删除历史 APK。

资源 Layer-A 的 Ed25519 签名与 Android Dev APK 证书是两条独立信任链。Layer-A 未具备真实批准的信任根时保持关闭，不影响同签 Dev APK OTA。


## 区分历史读取、Dev 物料和最终验收

- `python3 tools/ci/verify_release_bundle.py MIKA_V4.4/release_manifest.json --mode history` 仅读字段状态，明确输出 `HISTORY_ONLY`，不会批准发布。Python 函数 `verify_release_manifest` 也仅做历史字段校验。
- Dev 构建和推广的证据是已确认同源在跑的 Relay 与工作流的实际 APK 全哈希、已签名内容内的完整 Git 戳、包名、arm64-v8a、版本、尺寸、唯一原签证书。机主未完成真机验收时仍标 `manual_qa=PENDING_MANUAL_QA`；不得以工作流成功代替验收。
- 最终归档需真实完成并复核对应测试，`release_status=FINAL_ACCEPTED`、`manual_qa=PASS`、没有未解决的 `blocked_reason`，原 T01–T33 及清单明列的所有附加测试均 PASS。禁止用脚本把未测试、已禁止或未授权的项目填为 PASS。若验收范围调整，必须先另行核定验收口径。本工具不创建测试结果、不替代逐条核对原始回执、完整公网下载及唯一真机检查。
- 在可信终端下通过与工作流相同的已固定 SSH 通道现取 JSON 回执（不采纳外部来历不明的 JSON）。下载同一构建产物，准备实际已校验的 Relay 文件及 Android SDK 的 `aapt`、`apksigner`。下列只读命令均要求非零即停；补记文档后的 HEAD 不是物料 revision。归档工具核对保存的回执与本地文件，不会自行联网，也不能证明一份任意 JSON 的来源或新鲜度。

```bash
set -euo pipefail
[[ "$REV" =~ ^[0-9a-f]{40}$ && "$RELAY_SHA" =~ ^[0-9a-f]{64}$ ]]
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=10 "$DEPLOY_ALIAS" \
  "python3 -I -B - '$RELAY_SHA' '$REV'" < tools/ci/verify_live_relay.py |
  python3 -I -B tools/ci/verify_live_relay.py --check-stdin "$RELAY_SHA" "$REV" > "$FRESH_RECEIPT"
python3 -B tools/ci/verify_release_bundle.py MIKA_V4.4/release_manifest.json --mode final \
  --git-sha "$REV" --apk "$APK" --relay "$RELAY" --live-report "$FRESH_RECEIPT"
```
