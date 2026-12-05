# All In 1.3.0-test（构建 214）更新日志

> **对比基线**：GitHub 仓库 `main` 最新版 **`v1.2.199-test`（构建 207，`f5471f58`）** → 当前 **`1.3.0-test`（构建 214）**（累计包含 `1.2.200-test / 208` 与 `1.3.0-test / 209–214` 全部改动）。

---

## 一、核心新功能与交互升级

### 1. 治理页 CSV 日志导出升级（212–214）
- **三类导出内容**：在「治理 → 用量分析」与「治理 → 运行与明细」新增底部抽屉式导出面板，支持：
  1. **全部调用流水**（42 列完整请求/尝试/耗时/失败诊断明细）；
  2. **仅失败与异常诊断**（快速聚焦排障）；
  3. **按模型 / 按供应商用量汇总 CSV**（16 列完整指标，含请求数、失败数、尝试数、输入/输出/缓存读写/推理 Token、缓存命中率、平均 TTFT、平均耗时、解码速率，按总 Token 降序并附总计 `TOTAL` 行）。
- **6 档时间范围 + 供应商筛选**：支持 `今天（00:00 至今）`、`近 1 天（24 小时）`、`近 7 天`、`近 30 天`、`指定日期（本地 00:00–23:59，严格校验拒绝无效日历日期）`、`全部已留存`；记忆常用范围，从运行明细打开时自动继承当前诊断筛选与失败态。
- **Android SAF 系统文件选择器保存**：原生端调用 `ACTION_CREATE_DOCUMENT`（兼容 `minSdk 24`）让用户自由选定目录保存分享，自动生成规范文件名（如 `allin-summary-model-7d-YYYY-MM-DD.csv`），独立后台线程写入并回报条数与体积；浏览器端访问自动降级为带鉴权的 `fetch + Blob` 下载。
- **表格安全与移动端边界**：统一附加 UTF-8 BOM（Excel/WPS 打开中文零乱码）、中和表格公式注入（`= + - @ \t \r`）、明细导出设置移动端上限（5,000 行 / 6 MiB 防 OOM）。
- **弹窗层级、动效与名称收口（213–214）**：纯 GPU 合成抽屉动效与滑动分段胶囊；修复导出抽屉与全局液态玻璃下拉菜单（`.glass-menu-overlay`）的 `z-index` 层级遮挡并支持返回键两段式关闭；统一导出与诊断筛选的供应商下拉列表，剔除 `placeholder` 未接入占位项与零凭据空条目，全部映射为与「供应商」页一致的正式品牌名（自定义供应商显示真实名称而非裸 UUID）。

### 2. 供应商运行状态诊断与首页体验优化（208–211）
- **诊断维度分列（208 / 211）**：管理面板诊断区新增供应商级运行状态，分列展示推理结果、额度观测与凭据续期；`ProviderDiagnostics` 在保留主 `failureKind` 的同时独立输出白名单过滤后的传输层来源 `transportFailureKind`、`upstreamStatus` 与 `requestCounts`，严守凭据隐私边界（不输出令牌、刷新值与账号标识）。
- **16 类细粒度故障归因（209）**：细化认证、限流、上下文超限、内容策略、本地拒发、下游取消、上游明确错误与传输异常的区分，非 429 明确上游 HTTP 状态码不被伴随传输故障掩盖。
- **首页额度排版与临时故障补试（208 / 210）**：首页额度查询遇到临时故障且页面仍可见时自动补试一次并保留上次成功观测结果；修复 ZCode 多模型赠送单位及超长非积分额度在移动端窄屏挤压标题成单字竖排并横向溢出的问题，改为上下分层与自动换行标签芯片（带千分位格式化）。

---

## 二、安全、加密备份与账本可靠性加固

### 1. 加密整机备份 v2 兼容信封与恢复策略闭环（211–212）
- **v2 认证信封格式**：`.aibk` 升级支持 v2 格式（40 字节头部含版本号、flags、PBKDF2-HMAC-SHA256 600,000 次参数全量纳入 AES-256-GCM AAD，密文内采用二进制分帧 manifest 校验 `config` 与 `protection` 两组件的精确长度与常量时间 SHA-256 摘要），缺组件、截断或篡改直接拒收；修复 API 24–25 PBKDF2 回退路径中间派生密钥缓冲清零。
- **零凭据泄漏保护摘要**：导出时在运行态同步抓拍当前账号命中的刷新防重放保护摘要（仅域分离 SHA-256 摘要，不含明文令牌、账号标识或本机 HMAC 密钥）；不含用量账本、隐私脱敏密钥与会话映射。
- **同机 / 换机 / 旧版 v1 恢复语义**：通过本机随机非敏感安装来源摘要区分同机恢复与换机/清数据恢复并在确认框明确提示；v2 恢复先对旧基线与 MiniMax 日志做全量 fail-closed 预检，再以**单调并集**落盘（只增不减、未知仅可升为已消费、绝不回退或删除已有记录）；旧版 v1 备份因不含保护状态，恢复时自动将其一次性刷新凭据标记为不确定并拒绝自动续期，要求走官方重新授权（且重登仅签发新凭据，绝不清除历史防重放记录）。

### 2. 刷新防重放账本保留式只读归档分片（209 / 211）
- `MiniMaxRefreshJournal`（32 片 × 512 = 16,384 条）与通用供应商分舱围栏（16 片 × 4,096 = 65,536 条）支持崩溃安全的保留式只读归档轮转：先原子写入并同步只读归档分片，再裁剪活跃分片已归档的 `spent` 条目，**永不淘汰任何一条防重放记录**。
- 修正无锁 `stats()` 并发读序、全 `pending`/`unknown` 满额诊断口径与 `sync` 失败防碰撞；在线/离线导出统一读取全部分舱并兼容短标记。
- 修复 MiniMax 账本达 90% 高水位或满额时后台仍每 30 分钟空转的问题：高水位与满额即刻暂停后台调度，满额归类为本地未发送（`RefreshNotSent`），绝不误判凭据失效或误踢账号。

### 3. 运行账本卫生与交付门禁（211）
- 修复 `UsageLedger.init(null)` 相对目录泄漏与 `openWriter` / `saveGaps` / `appendRawLineResult` 空守卫，清理工作树残留测试账本，完善 `.gitignore` 并在打包流程加入禁含 `ledger-*.jsonl`、`app/usage/`、`PROJECT_MEMORY.md` 与任何密钥/安装包文件的硬断言。

---

## 三、稳定性、路由与各供应商协议对齐（208–211）

- **WorkBuddy / WorkBuddy AI**：修复刷新有效期残留导致的误判掉线；新增错峰提前续期、90% 预算闸门、后台调度、有界退避与落盘补试；新增 `WorkBuddyReasoningCoalesceStream` 思考段归并；登录页补充 `download.codebuddy.ai` / 全局代理说明与一键复制授权链接。
- **MiniMax Code**：支持后台到期检查；收紧访问令牌时间契约（对齐 `opencode-minimax-auth@0.2.12`，`parseAccessExpiresAtMs` 仅接受秒级有限正整数 `[60s, 365天]`、`BigDecimal` 精确判整与防溢出，取消静默 `+3600s` 回退），`refreshChecked` 同步拒收省略或未轮换 `refresh_token`，夹紧设备码轮询间隔与有效期上限，移除无调用死方法；签到状态读取异常返回可安全重试状态。
- **ZCode**：修复 WebView 登录流（移除易打断回调的桌面中转改写、识别 `code=3004 invalid_flow` 终态、禁用误抓游客 JWT），补齐 `zai_cn` 国内站 `zchat.z.ai` 与 `BigModel` 登录入口；修复 PAT 失败自动切号、延迟换取不覆写空 Key、旧静态 Key 清理与纯 PAT 池目录识别。ZCode 礼包保持手动领取。
- **GitHub Copilot**：支持短期凭据后台到期检查；新增 `CopilotOpaqueStore` 支持 `reasoning_opaque` 跨轮持久化与工具调用回填。
- **Antigravity**：新增端点记忆与裸 429 防级联保护，避免单点限流拖垮整池。
- **通用路由与协议硬化**：新增 `StreamLoopGuard` 流式复读熔断、`CommercialKeyPool` 本机代理与商业中继故障分流、`ContextLimitRetry` / `PrefillCompat` / `AnthropicShapesPolicy` 的 400/422 兼容重试与形态规整，以及豆包工作、Qoder CN、小浣熊、Trae CN 多项流式与协议边界加固。
- **签名与开发规范**：发布签名默认别名统一为 `gaeul`（文档同步更新于 `docs/RELEASE_SIGNING.md`），工作树 `AGENTS.md` 同步更新至最新协作口径。

---

## 四、测试与验证口径（实测与未测严格区分）
- **已执行自动化回归**：
  - 前端面板回归（`node scripts/run-dashboard-regressions.cjs`）：**75/75 通过**（含新增 `dashboard-csv-export.cjs` 覆盖 3 档范围/6 档时间/SAF 桥/Web 降级/层级校验/占位项过滤/正式名称映射与 360px 零溢出）。
  - Gradle 全量离线测试 + Release Lint + 原签构建（`:app:offlineTests :app:lintVitalRelease :app:assembleRelease`）：构建 212 全量 **656 项任务全通过**（含新增 `UsageCsvExportOfflineTest` 50 项断言、`BackupRestoreTransactionOfflineTest`、`MiniMaxRefreshJournalOfflineTest` 等）；构建 213–214 仅改动 `dashboard.html` 与前端测试，复跑 `BridgeRequestValidatorOfflineTest`（8,685 项）+ `UsageCsvExportOfflineTest`（50 项）+ `lintVitalRelease` + `assembleRelease` 全通过，`APP_USAGE_EXISTS=False`。
- **已执行原签与 `emulator-5580` 实机复核**：
  - `apksigner verify` 确认原签证书一致（`CN=Gaeul`，SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`）。
  - `emulator-5580` 保留数据覆盖安装 `versionCode=214` 通过，`:3425` `/api/health` 返回 `HTTP 200 (ok:true)`，零崩溃日志，原有账号池完整保留。
  - 实机验证治理页导出抽屉动效排版、Android SAF 系统文件选择器拉起、连续双轮真实落盘（汇总 CSV 401 B + 7 天流水 CSV 77,699 B / 283 条记录，均带 UTF-8 BOM）、供应商筛选前台浮层层级与正式名称展示、Android 返回键两段式关闭全部正常。
- **未执行项**：
  - 未在 210–214 改动后重复执行全量真号上游推理联调（沿用 209 已验真号基线）；
  - GitHub 提交、推送、Tag 与正式 Release 尚未执行（待明确授权与最终版本号确认）。
