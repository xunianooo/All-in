# All In 1.3.1-test（构建 267）本地候选包

> 2026-12-10（UTC+8）。在 Build 266 本地候选基础上移植 Trae CN 0.2.67 的目录与调用身份配对。签名 APK 的包名为 com.gaeul.allin，minSdk 24 / targetSdk 34。

## Trae CN 改动

- 个人 CN 账户同步时补查 IDE 3.4.30 批量目录。SOLO 已列出的模型沿用原调用身份。符合 All In 可见规则的 IDE 独有模型跟随账号目录记录调用身份，普通模式和目录产生的 Max 模式均在同账号内使用该身份。企业账号不走补充目录。
- IDE 批量请求有独立的 8 秒预算，失败保留本次已获得的 SOLO 目录。Trae 批量目录的响应上限由 2 MiB 调至 4 MiB，认证、续期和单函数目录沿用原上限。本次同账号上游批量响应解压后为 2,130,815 和 2,310,958 字节。
- 保留 All In 对上游隐藏模型的目录过滤。IDE 独有的 DeepSeek v4.1 Flash 350K 已通过直连验证，作为上游标记隐藏的条目，仍不出现在 All In 模型列表。标准版 DeepSeek v4.1 Flash 继续按 SOLO 目录路由。

## 验证

- 使用现有 Trae CN 个人账号和本地 npm 插件 0.2.67 直连。两套批量目录的原始去重条目为 SOLO 98、IDE 105。DeepSeek 350K 普通响应 200、stop，约 2.46 秒。SSE 200、正文、stop、[DONE]，约 1.21 秒，两次都收到上游 done。
- TraeGatewayHttpTest、TraeModelsOfflineTest、TraeProtocolOfflineTest 及 lintVitalRelease 通过。回归含解压后超过 2 MiB 的双批量目录、共享模型身份、IDE 独有及 Max 身份、隐藏条目、IDE 401 回退与企业范围。
- 原证书 v2/v3 校验通过。仅在 emulator-5580 原位从 Build 266 升级并复测，账号与两类凭据保留。最终 APK 账号目录同步 200，约 1.48 秒，得到 56 个可见模型；Kuka-T 进入 /v1/models，并在账号模型元数据中绑定 IDE。6 条隐藏新增记录未进入模型列表。
- 最终 APK 的标准 DeepSeek v4.1 Flash 普通响应 200、stop，约 1.27 秒；SSE 200、正文、stop、[DONE]，约 1.17 秒。Kuka-T 的实际完成仍受上游排队影响，本次装机按用户要求以 DeepSeek 验证。
- 本地候选可用。公开发布继续搁置。Build 267 已通过 emulator-5580 的 Root 守护接管、失败退避和真实网关拉活测试；实体手机上的 Root 管理器授权、开机模块与厂商冻结兼容待验。APK SHA-256 为 feb0769a2b37843877f8adb4e5ce43a3c43ea4a375ffb738dca35f1389e70148。

---

# All In 1.3.1-test（构建 266）本地候选包

> 2026-12-10（UTC+8）。基于 Build 265 源码 `20314dd`。包名为 `com.gaeul.allin`，默认端口为 `3425`，`minSdk 24 / targetSdk 34`。

## Build 266 · 修复内容

- Antigravity 停用记录写盘失败时保留本次运行中的停用状态，并向控制台报告未确认落盘。后续读取状态时按间隔补写。补写成功前若进程退出，尚未写入的停用记录无法从磁盘恢复。
- 冷却判定和 CatPaw 流解析支持 LF、CRLF 和单 CR，兼容现有的截断判定、事件上限和取消检查。
- MiniMax、Copilot、Cline、Qoder 的相关认证和元数据请求在异常退出时也会释放连接与流。供应商请求字段、刷新防重放及账号按稳定身份和站点隔离的规则沿用现有实现。
- Root 看门狗连续拉活失败或进程反复退出时逐步退避，退避上限为 120 秒。同一进程稳定存活 30 秒后重置退避。升级时已经运行的旧脚本可在 Root 设置中停止并重新启动守护以载入新脚本。
- 修正局域网面板的回归断言，覆盖经 Android 网络接口确认的共享 IPv4，同时验证旧的通用 IP 字段仍按原规则回退。

## Build 266 · 定向验证

- 10 个 Java 定向回归、3 个面板专项、五段内置脚本的 ES2018 解析和 `lintVitalRelease` 通过。隔离 shell 夹具验证看门狗退避、稳定进程重置以及停用时终止拉活。
- 原证书 v2/v3 签名校验通过。APK 内置 `dashboard.html` 与源码逐字节一致。APK SHA-256 为 `a7390bcde75b1716894a89cd09788ff3fdc296c96214d3e89fcc3a46b443215c`。
- 仅在 `emulator-5580` 原签覆盖 Build 265 → 266。28 个供应商配置、11 个账号槽位及管理和推理凭据保留。模拟器 Wi-Fi 接口地址上的模型目录返回 123 项，Bearer 与 `x-api-key` 验证通过，两类凭据串用均被拒绝，跨来源管理请求为 403，错误口令提前拒绝后正常请求可重试。WorkBuddy 普通请求和 SSE 均为 200，SSE 收到 `[DONE]`。
- **Conditional Go**。可交付本地候选包。公开发布前待在真实 Root 设备上复核已有守护升级后重启加载脚本、退避与恢复。当前构建未发布。

## Trae CN 0.2.67 · 独立评估

- 两套本地 Trae 插件的版本和相关源码文件一致。上游 5 项目录和调用用例在隔离 Node 夹具通过。个人 CN 账号的 IDE 补充目录与 IDE 调用身份配对，重复项沿用 SOLO，补充目录失败时回落到已有 SOLO 结果，Global 目录维持单次读取。
- 本构建延后移植。上游记录来自一份桌面个人账号样本，新增模型的记录覆盖接单与排队。待用现有 Android 个人 CN 账号确认模型目录差异，以及至少一个仅 IDE 可见模型的完整普通响应和 SSE，再决定是否引入账号级模型来源标记。同一个更新应包含目录、调用和失败回落。

---

# All In 1.3.1-test（构建 265）候选包

> 构建 265 基于已发布的 Build 264。包名为 `com.gaeul.allin`，默认端口为 `3425`，SDK 范围为 `minSdk 24 / targetSdk 34`。

## Build 265 · 局域网客户端接入

- 接入页按后端返回的确认状态提供局域网口令。短口令仍可用于本机，局域网模式会提示生成新口令并避免复制不可用的口令组合。
- 局域网地址按 Android 的 Wi-Fi 和以太网输送接口选择。VPN 与蜂窝接口不参与候选，来自已确认本地链路的共享 IPv4 可以显示并复制。
- 提前拒绝且尚未消费请求体时关闭该 HTTP 连接，避免客户端复用连接后再次报错。管理与推理凭据继续隔离，跨来源管理仍拒绝。

## Build 265 · 候选包验证（2026-12-09，UTC+8）

- 4 个定向 Java/HTTP 任务与 5 项面板回归通过，`lintVitalRelease` 通过，5 段脚本逐段通过严格 ES2018 解析。
- APK 原证书验证通过，v2/v3 有效。SHA-256 为 `5322e8db2ed7c10dfe746f61911de69d05a0486fd0e3ad89983a849f45fcff0d`。内置 `dashboard.html` 与已验证的源码文件逐字节一致。
- 仅在 `emulator-5580` 原签覆盖 Build 264 → 265。两类凭据、28 个供应商配置及 11 个账号槽位保留。Wi-Fi 接口 IP 回显正确，非回环 `/v1/models` 返回 123 项，Bearer 和 `x-api-key` 均通过。鉴权串用为 401/401，跨来源管理为 403。错误口令 POST 返回 401 和 `Connection: close`，随后正确请求返回 200。实际 WorkBuddy 普通对话及 SSE 都通过，SSE 正常输出 `[DONE]`。
- **Go**。用户确认真机同 Wi-Fi 局域网接入验收无异常，原定发版验收条件已完成。Build 265 保持待发布状态。

---

## Build 264 · Android 发版复审修复

- **Codex 刷新防重放**：实际刷新前持久化写入围栏，发送后结果不明时保留，覆盖后台、推理和手动凭据导入。确认未发送时允许重新尝试，仍有效的 access token 可继续服务。
- **账号及恢复**：豆包工作拒绝旧会话迟到的 Cookie 写回，保留当前会话正常轮换。加密恢复在替换配置前持久化事务和回退数据，应用重启可收尾。账号导入回执区分已应用和持久性未确认。ZCode、Codex 登录保留短时完成回执，ZCode 可对同一流程重试本地写盘。
- **协议与路由**：Copilot 只对明确结构化协议拒绝切换 Responses。通用 Chat 对齐入站和出站流式意图，区分空错误字段与明确错误信封。Qoder 统一各终态归还租约，保留已识别冻结队列的快速 503 及组内终止策略。路由组改名、删除和回读统一刷新模型面，关闭开关时立即锁定编辑。
- **目录与额度**：第三方目录在时间预算内尝试全部启用 Key，合并完整结果。部分失败或空目录保护原勾选。Trae 余额可从后台 worker 进入续期围栏，统一 4011 限速分类。MiniMax 的 credits 和 M Plan 独立读取。内置 ZCode Plan 的模型额度耗尽按 429 处理，礼包仍只允许手动领取。
- **平台约束**：内置控制台保留 ES2018，最低验证内核为 Chromium 69。Android 更新任务在系统时间回拨时仍尊重退避。CI 保持仅手动触发。

## Build 264 · 验证结果（2026-12-09，UTC+8）

- **定向回归**：21 个 Java 专项和 10 项 Node 面板专项最终通过，`lintVitalRelease` 无问题，五段控制台脚本通过 ES2018 解析。Codex 不确定响应的独立 JVM 往返为第一次发出 1 次刷新 POST，重启 JVM 后发出 0 次。Qoder 合成回归核对首选排队、获准后重发被拒及正常完成均发起租约清理。备份用例覆盖配置替换及快照发布等中断点。
- **原签覆盖**：仅在 `emulator-5580` / `AllIn_UserTest_API34` 从 Build 263 原地覆装至 264。管理凭据、推理口令、28 个供应商配置和 11 个账号槽位保留。冷启 709 ms，`/api/health` 200，`/v1/models` 返回 123 项，管理与推理凭据误用均获 401，跨来源管理请求获 403，进程无 Java 崩溃或控制台未捕获脚本错误。
- **已安装包定向请求**：合成双 Key 两轮共 4 次直连目录请求，完备时返回两把 Key 的并集，部分失败时回 `complete:false`，未保存测试供应商。WorkBuddy 真号短流式 200 并输出 `[DONE]`。Trae、豆包工作和 MiniMax 真号额度接口各返回 200 及有效额度记录。Qoder 真号推理在 328 ms 返回 HTTP 503 和 `p4`，对应已确认的上游排队。设备中无 Codex、Copilot 或 ZCode 真号，相关异常路径以本地合成回归验收。

## Build 263 及更早的历史发行记录

> 原对比基线为 GitHub `v1.3.0-test`（Build 214，commit `d29d18d`），下文验收数据均属于各自标注的历史构建。

---

## 一、核心新功能与修复汇总（215 → 263）

### 0. 全平台可登录供应商防隔夜掉线治理、WorkBuddy 方案 B、账号路由修复、液态玻璃 Dock 优化、弱动效模式、独立终审安全收口、Android 7.0（API 24）实机收口与实测体验修复（223–263）
- **构建 263 · 第三方自定义 API「拉取云端模型」完全按上游最新列表刷新并自动清除已下线旧模型**（`dashboard.html`、`StandardModelCatalog.java`、`tests/dashboard-custom-selection.cjs`、`StandardModelCatalogHttpTest.java`）：
  - **【P1】根治旧/不可用模型粘连无法清除**：移除第三方 API 编辑页点击「拉取云端模型」时把既有 `selectedModels` 强行合并回新列表的逻辑，改为直接以云端最新去重目录替换候选池，并自动从已勾选池中剔除上游已下线的旧模型（仍在线的原有勾选自动保留、新增模型默认不勾选；在状态行与 Toast 明确提示自动清除数量；拉取失败、取消或草稿变更时仍原样保留既有选项）；
  - **【P2】禁用目录 HTTP 缓存与保存后联动刷新**：前端请求补充 `cache: 'no-store'`、后端 `StandardModelCatalog.fetchDetailed()` 显式设置 `setUseCaches(false)` 与 `Cache-Control: no-cache` / `Pragma: no-cache`（位于自定义请求头之前不覆盖显式配置）；保存/删除自定义供应商后经 `customProviderWrite` 联动调用 `gatewayAccessPolicyChanged()` 即时同步「接入」页暴露模型列表；
- **构建 261–262 · Qoder CN 对齐上游 `@magpie-community/opencode-qoder-auth@0.2.94` 修复与冻结队列快速收敛**（`QoderAuth.java`、`QoderFailurePolicy.java`、`QoderStream.java`、`QoderUsage.java`、`GatewayAccessCatalog.java`、`GatewayServer.java`、`LoginActivity.java` 及多组 Qoder 回归）：
  - **【P1】升级协议版本、补齐单候选 10605 排队轮询与 `p4` 冻结队列快速收敛**：`COSY_VERSION` 升级至 `1.1.102-hotfix.6`（对齐 Qoder CN 桌面端 `0.6.6`）；单候选调用遇 `10605` 时按 `queue/status` 轮询并在完成或放弃时 best-effort 调用 `ask/finish` 释放服务端队列租约；识别服务端侧 `p4 / RESOURCE_LIMIT` 冻结队列并在 ~0.4s 内释放租约、明确返回 `HTTP 503`（不再挂死 60s–240s 或超时误报 `502`）；
  - **【P1】过期可续期账号路由门禁、目录 401/403 自动刷新与 BOM 防烧令牌**：`GatewayAccessCatalog` 保留过期但持有有效 `refresh` 的 Qoder 账号可路由；`syncQoderCatalog` 遇 401/403 自动进围栏刷新并维护多账号目录并集；`QoderFailurePolicy`/`QoderStream` 剥离 UTF-8 BOM 防误判 401 烧毁一次性刷新令牌；修复 `QoderUsage` 401 自动刷新、`poll()` 嵌套 `data`/非空 `uid` 校验、RFC3339 1–9 位小数秒解析、提示词清洗与 `LoginActivity` 非 HTTP Scheme 拦截；
- **构建 256–260 · 路由组自定义名称同步 Agent、All In 风格改名弹窗与删除同步修复**（`GatewayServer.java`、`dashboard.html`、`tests/dashboard-group-custom-name.cjs`、`RecentUsageRoutingHttpTest.java`）：
  - **【P1】路由组支持自定义名称同步显示名与调用 ID**：后端 `/v1/models` 为路由组写入 `name` / `display_name`、`/api/groups` 支持可读 Unicode 自定义组 ID（保留 `group/` 命名空间）及 `previousId` 自动迁移白名单；前端在路由组卡片提供独立「改名」入口按钮、点击动效反馈与 All In 风格自定义改名弹窗（实时预览显示名与 `group/<调用名>`，支持重名自动后缀去重）；
  - **【P1】修复路由组删除仅变灰未消失及模型列表未同步消失问题**：修复路由组删除动作落地与 DOM 移除链路，并在路由组变更/删除成功后同步联动刷新「接入」页暴露模型列表、测试面板与 ETA 卡片；
- **构建 255 · 4 项用户实测反馈 Bug 精准修复**（`dashboard.html`、`tests/dashboard-bugfix-255.cjs`）：
  - **【P1】关闭路由组开关后锁定全部路由组编辑入口**（禁用新建、容器 `inert` / `pointer-events:none` 及事件守卫拦截）；
  - **【P1】修复 Android 16 弱动效/关闭系统动画点击右上角绿色盾牌进入白板**（`.ka-stagger` 改为默认可见 + `from { opacity:0 } both`，弱动效显式强制可见，补齐无源卡片进入保活页的路径清理）；
  - **【P1】修复账号列表「更多操作」弹出「备注 / 移除」后整屏变白色蒙版**（收窄 `#account-manage-modal` 样式选择器排除 `.glass-menu-overlay`）；
  - **【P1】修复网关高级设置杀后台冷启显示 `读取失败: IOException` 并回退默认值**（幂等 `GET` 原生桥冷启短退避重试，网关就绪与进入高级设置页自动补拉最新配置）；
- **构建 254 · Android 7.0（API 24，Chrome 69 WebView）实机首启实锤 P0 控制台语法崩溃彻底修复**（`dashboard.html`、`tests/dashboard-api24-webview-compat.cjs`、`scripts/run-dashboard-regressions.cjs`）：
  - **【P0】根治 Android 7.0 系统 WebView（Chrome 69）控制台脚本解析崩溃与运行期缺 API 故障**：实机在 Android 7.0（`ro.build.version.sdk=24`）冷启 Build 253 时捕获 `Uncaught SyntaxError: Unexpected token .`（`dashboard.html:8260`、`:11780` 与 `:24284`），导致主脚本完全无法执行、控制台停死在「读取网关状态」。现将 `dashboard.html` 全量 **226 处** ES2020/ES2022 语法（216 处可选链 `?.`、9 处空值合并 `??`、2 处 `.at(-1)`）全部安全改写为自包含 ES2018 写法，并在主脚本内补充零开销 `Animation.prototype.finished`（Chrome < 84）、`Array.prototype.flatMap`（Chrome < 69）与 `Element.prototype.replaceChildren` / `DocumentFragment.prototype.replaceChildren`（Chrome < 86）兼容垫片（现代 WebView 自动跳过）；新增逐字符词法剥离守卫 `tests/dashboard-api24-webview-compat.cjs` 纳入 **77 项**前端回归守门防回退；
- **构建 248–253 · 独立发版终审安全与持久性全面收口**（`GatewayServer.java`、`GatewayManagementCredential.java`、`GatewayAccessPolicy.java`、`ResponsesBridge.java`、`MainActivity.java`、`LoginActivity.java`、`GatewayService.java`、`DesktopDurableReplace.java`、`AndroidManifest.xml`、`backup_data_extraction_rules.xml` 及多组新增/修订回归）：
  - **【P1】管理面与推理面彻底分离及口令碰撞隔离与轮换**：禁止管理凭据直调 `/v1/*` 与 `/v1/models`；在首次设置、修改口令、通用配置写入与备份恢复中直接 400 拦截与 `GatewayManagementCredential` 重合的 `authKey`；旧配置若已重合，立刻禁用该口令推理与导出、持久化隔离指纹并阻断非回环（LAN）管理请求、保留手机本机修复入口，支持用户更换独立推理口令并在手机原生弹窗显式确认后原子轮换管理凭据（含父目录同步，旧 LAN 管理链接立即 401 失效）；
  - **【P2】Responses 文本 SSE 补齐 `logprobs: []`**（`ResponsesBridge.java`）：`response.output_text.delta` 与 `response.output_text.done` 统一输出 `logprobs: []`，与 OpenAI Responses 规范及 Magpie 对齐；
  - **【P2】常规配置替换补齐父目录持久化同步与状态显式表达**（`GatewayServer.java`、`ConfigConsistencyOfflineTest.java`）：`rename` 成功后执行父目录 `fsync`（API 24 兼容 `Os.fsync`），替换前失败有限重试、替换后目录同步失败不自动重写且立即发布新配置并明确标记 `persistenceUnconfirmed`（下次确认落盘后清除）；
  - **【P2】Android 12+ 自动备份与双机迁移排除规则**（`AndroidManifest.xml`、`res/xml/backup_data_extraction_rules.xml`）：云备份与设备迁移显式排除九个应用目录域；
  - **【P3】局域网管理链接环回防护、Windows 长路径原子替换、WebView renderer 崩溃自愈及跨午夜回归夹具修复**（`MainActivity.java`、`GatewayService.java`、`DesktopDurableReplace.java`、`CodexDiagnosticsAndRedactionHttpTest.java`）：`copyManagementPanelLink()` 校验活动通配监听并取实际端口，`loopbackOnly`/未就绪时拒绝生成，前端先清 `#manage=` 再访问 `sessionStorage`；Windows 离线原子替换支持 `\\?\` 扩展长路径；WebView renderer 退出不中断活动 SSE 并自动重建控制台。
- **构建 247 · 发版前全 28 家供应商实机多轮 Agent 工具调用压测实锤 P0 跨协议缺陷修复**（`NativeAnthropicPolicy.java`、`NativeAnthropicPolicyOfflineTest.java`）：
  - **【P0】修复 Claude Code / `/v1/messages` 连接 OpenAI 思考模型第 2 轮工具调用必报 400 缺陷**：`AnthropicBridge` 在第 1 轮会将 OpenAI 上游的 `reasoning_content` 合成空签名思考块 `{"type":"thinking","thinking":"...","signature":""}` 返回给客户端；此前 `NativeAnthropicPolicy.hasProtected()` 未区分「带非空签名的原生思考块」与「无签名空 `signature` 思考块」，导致客户端第 2 轮回传历史时被 `Protected Anthropic history requires a native Anthropic target` 拦截返回 HTTP 400。现新增 `isUnsignedThinking()` 精准放行无签名且无不透明扩展字段的桥接思考块交由 `AnthropicBridge` 安全剥离，同时 100% 保持带非空 `signature`、`redacted_thinking` 及含不透明字段思考块的原生保护与隐私/敏感词检查红线；
- **构建 246 · 发版前全量复盘与上游（`magpie@08a0c64c4` + `npm-plugins`）逐项核对收口**（`RefreshFenceDirectoryCoordinator.java`、`BackupProtectionState.java`、`ZCodeAuth.java`、`WorkBuddyAuth.java`、`GatewayAccessCatalog.java`、`GatewayServer.java` 及多组新增离线/环回回归）：
  - **【P0】ZCode 重登刷新/清除订阅状态 `plan` 不再被 `duplicate` 拦截**（`ZCodeAuth.java`、`GatewayServer.java`）：`ZCodeAuth.SignIn` 新增 `planChecked` 并在有效订阅且空 `productName` 时默认回填 `"Coding Plan"`；`/api/auth/zcode/poll` 与 `addZCodeAccount()` 放行 `jwt`/`device`/`uid`/`plan` 变更（以及 `planChecked && empty` 清理失效 `plan`），防止首登订阅查询超时或后续开通/退订 Coding Plan 的静态 Key 账号永久锁死在旧状态；
  - **【P1】备份恢复保留内存态未落盘 `SPENT(s)`、在途刷新禁止 `releaseUnknownRefreshFence`、损坏围栏重载清除旧缓存**（`RefreshFenceDirectoryCoordinator.java`、`BackupProtectionState.java`、`GatewayServer.java`）：`markInFlight`/`clearInFlight` 补齐 `synchronized`，`invalidateDiskCachePreservingInFlight()` 保留内存态 `s <provider>` 并在 `BackupProtectionState.mergeMonotonically()` 单调合并持久化；`releaseUnknownRefreshFence()` 遇活跃 `state.inFlight` 立即跳过；`loadProviderRefreshFenceLocked()` / `loadLegacyRefreshFenceLocked()` 改为全量解析成功后再原子替换 `archived`/`legacy`，避免损坏恢复或删除 legacy 文件后残留旧记录；
  - **【P1】Raccoon 待补写凭据键规范化与全供应商轮换防呆收口**（`GatewayServer.java`、`WorkBuddyAuth.java`）：`ensureRaccoonToken()` 统一使用 `"id:" + accountId` 作为 `pendingRotation` 键（与 `scheduledTokenDeadline` 的 `storedTokenIdentity` 完全对齐，恢复后台指数退避补写）并在 `commit` 成功及 `ConfigRecoveryBlockedException` 内锁内清理；`tokenFields("raccoon")` 补入 `"lastRefresh"`；WorkBuddy/Cline CAS 保留补 `!backupRetired && !stopping` 守卫（Cline 同步保留 `email`/`uid`），Qoder `qoderPersistRefresh()` 改判 `qoderOneUseRefresh(next)`；`WorkBuddyAuth.exchange()` 对齐上游 `opencode-workbuddy-auth 0.2.58` 识别响应体 `msg`/`message` 内的 `invalid_grant`；
  - **【P1】ZCode 分组 Gift 路由/探测/用量租约/会话亲和/响应回显与 `off: true` 一致性收口**（`GatewayServer.java`、`GatewayAccessCatalog.java`）：统一 `zcodeHasAnyEnabledJwtAccount()`、`zcodeSessionAccounts()` 与 `GatewayAccessCatalog` 使用 `AccountGenerations.enabled(a)` 识别软禁用（`off: true` / `status: "off"`）；`/api/test-model` 规范化自定义别名前置、分组 Gift 准确返回 `billing="gift"` 与 `all_keys_cooling` 判定；`usage` 策略路由组修复 `preferredRoute` 被同模型 Gift 抢占并补齐 `ATTEMPT_LEASE` 正常结算、会话亲和 `AffinityDelivery` 与 `order` 模式下 Gift 优先于已绑定同模型 Coding Plan；`/v1/responses` 原生独有字段在混合组 `["zcode/<m>", "codex/<m>"]` 跳过同模型 ZCode 付费候选顺利切至 `codex`；冷启动缓存未命中时 `isModelRefLive()` 放行 ZCode 候选、`giftSummaryFailure()` 保留 HTTP 401 提示重登、分组 Gift 响应正确回显请求组名 `group/...`；
- **构建 245 · 发版前独立对抗审查收口：同目录跨实例围栏协调、双槽位共享刷新在途隔离、ZCode 分组按序 Gift 调度与前端/诊断/API24 兼容修复**（`RefreshFenceDirectoryCoordinator.java`、`GatewayServer.java`、`BackupProtectionState.java`、`dashboard.html`、`GatewayLifecycleRuntime.java`、`app/build.gradle` 及多组新增/扩充回归）：
  - **【P1】同目录跨实例刷新围栏协调器与备份恢复事务整合**（`RefreshFenceDirectoryCoordinator.java`、`GatewayServer.java`、`BackupProtectionState.java`）：按规范化目录路径 + 弱引用注册表 + 活跃 `inFlight` 强保活管理进程内权威围栏状态；严格遵守单向叶子锁序 `ENGINE_SERIAL → 供应商条带锁 → GatewayServer.this → RefreshFenceDirectoryCoordinator`（持目录锁期间仅操作围栏内存与围栏/归档文件及 `fsync`）；彻底消除新旧 `GatewayServer` 同目录并发时同摘要双重预留、不同摘要整文件覆盖及旧实例晚结算丢记录问题；`BackupProtectionState.capture/mergeMonotonically` 纳入同一协调边界，恢复写盘后自动重载磁盘缓存并完整保留退休旧实例仍在途的 `inFlight`，同时 `capture` 合并内存未落盘 `spent` 记录不丢保护态；
  - **【P1】双槽位共享 refresh 物理在途保护与全供应商提交边界收紧**（`GatewayServer.java`）：将物理在途表 `inFlight` 与 `activeReservations` 彻底解耦，禁止同 `(provider, refresh digest)` 并发双发或在首次刷新在途时抢发 Plan B 恢复试探；Raccoon / WorkBuddy / WorkBuddy AI / Qoder / Cline 在观察到新 refresh 轮换后立即提前落盘 `SPENT(s)` 并将 `inFlight` 覆盖至账号提交 `finally` 按 `attemptId` 精准清理（补齐 Qoder 刷新→提交空窗与 Raccoon/Qoder 同代非凭据变更 `pendingRotation` 保留）；Raccoon/WorkBuddy 登录路径改调 `releaseUnknownRefreshFence`（只清 `u`、绝不擦除已确认 `SPENT(s)`）；
  - **【P1】ZCode `gift-only` 请求级强隔离与路由组按序 Gift 调度**（`GatewayServer.java`）：存在启用 JWT 且无启用非空 `plan` 账号时，直连、分组与原生 Anthropic 路径均实施请求级强隔离（0 付费上游发送）；混池仅使用启用且非空 `plan` 账号作为 Coding Plan 候选（排除免费 JWT、未标注 PAT 与孤立 `keys`），保留纯静态 Key/PAT 池行为；在路由组 `group/...` 中将 ZCode Gift 作为对应 `zcode/<model>` 候选的一部分严格按组内顺序执行与 failover（绝不整组先 Gift），`gift-only` 含纯 JWT 无 `token` 账号仍保留组候选资格，Gift 失败/限流/冷却/不支持时严禁滑落同目标 Coding Plan 而按组切下一非 ZCode 目标，同请求同目标多付费账号最多查 1 次 Gift，`requiresNative=true` 跳过 OpenAI Gift 并支持组内原生 failover；
  - **【P2】控制面板、Codex 诊断与 API 24 测试兼容补齐**（`dashboard.html`、`GatewayServer.java`、`GatewayLifecycleRuntime.java`）：账号路由依据卡片区分「上次依据（刷新中）」与非 2xx/失配/乱序失败不可用并清旧缓存；`localStorage` 不可写时页面会话内保留弱动效手动选择；Codex `ConfigRecoveryBlockedException` 内存接管补记 `MEMORY_ONLY / local_rejection` 诊断；`GatewayLifecycleRuntime` 补齐 API 24/25 `startService()` 分支。
- **构建 244 · 对抗式复审收口（MiniMax 延迟清理队列并发/恢复边界加固 + 弱动效切回立绘）**（`GatewayServer.java`、`dashboard.html`、`Audit214To221FixOfflineTest.java`）：
  - `GatewayServer.refreshMiniMaxLease()` 将 `flushPendingMiniMaxAbandons()` 前移至 90% 高水位预算检查 `miniMaxJournalAheadBudgetAvailable()` 之前，避免滞留票据提前阻断提前续期；
  - `abandonMiniMaxTicketBestEffort()` 在已持 `GatewayServer.this` 锁时不再 `Thread.sleep(50L)`（避免持全局锁睡眠）；`flushPendingMiniMaxAbandons()` 保护并还原调用线程中断标志避免 `ClosedByInterruptException` 误失败；`retireForRestore()` 清空 `pendingMiniMaxAbandons` 防止备份恢复后旧票跨边界残留；
  - `dashboard.html` 弱动效模式关回标准液态玻璃时立即 `draw()` 首帧，消除切回瞬间的 16ms 空白闪烁；补齐中断标志保持与 `retireForRestore()` 清空队列离线断言。
- **构建 243 · 双轮静态审查实锤缺陷收口与六组离线/前端回归单测补齐**（`DoubaoWorkAuth.java`、`GatewayServer.java`、`KeepAliveScheduler.java`、`GatewayService.java`、`Audit214To221FixOfflineTest.java`、`tests/dashboard-dock-lens.cjs`）：
  - **【P1】豆包工作后台清理路径补齐 `2xx` 守卫与会话身份比对**：`DoubaoWorkAuth.deleteConversationOnWorker()` 补齐 `code >= 200 && code < 300` 校验后再吸收 `Set-Cookie`，并新增 `DoubaoWorkAuth.sameSessionIdentity()` 在延迟异步清理回调中校对当前活跃账号会话身份，彻底杜绝 2 小时后过时快照收到 401/403/5xx 或旧会话 `Set-Cookie` 毒化已重登的新账号；写盘失败告警同步补齐异常类名便于定位；
  - **【P2】`KeepAliveScheduler.recordStartRestricted` 改用单调时钟防时钟回拨绕过去重**：新增纯函数 `shouldDedupeStartRestricted()` 并持久化 `startRestrictedLastElapsed`（`SystemClock.elapsedRealtime()`），同次开机周期内（含进程重启）完全免疫系统时间回拨/前跳导致的 60 秒去重击穿与 24h 冷却恶化阈值误触发，设备重启后自动回退墙钟时间；
  - **【P2】MiniMax 未轮换 `abandonUnsent` 清理写盘失败补偿**：新增 `abandonMiniMaxTicketBestEffort()` 与进程内延迟清理队列 `pendingMiniMaxAbandons`（最多重试 2 次并在下次 `miniMaxJournal().begin()` 前自动冲刷已证明安全可释放的未轮换票据），消除 `:4394`/`:4433` 静默吞异常与瞬时 I/O 抖动导致的误锁；
  - **【P3】代码卫生**：移除全仓零调用死码 `GatewayServer.hasZCodePlanAccount()`；`GatewayService.refreshBackgroundExperiment()` 同步快照并还原 `TYPED_FOREGROUND_OK`；
  - **回归单测补齐**：在 `Audit214To221FixOfflineTest.testBuild243AuditFixes()` 补齐豆包清理非 2xx 拒收/200 吸收及跨重登防污染、`KeepAliveScheduler.shouldDedupeStartRestricted` 时钟回拨与重启回退、`MiniMaxRefreshJournal.abandonUnsent` 写盘失败与重试恢复、`AllInRawHeaderInputStream` 重复 `Host` 与 `HTTP/1.0 + Transfer-Encoding` 400 拒收、ZCode 过期会话 401 与真混池放行及死码消除断言；在 `tests/dashboard-dock-lens.cjs` 补齐 `<head>` 首帧脚本 → `localStorage` → `setReducedMotionEnabled(true/false)` → `__notifyMotionChange` 真实 Headless Chromium 全链路断言。
- **构建 242 · 首页「弱动效模式」开关 + 方案 A 非液态玻璃实底 Dock 栏 + 全页关闭毛玻璃模糊与过渡动画**（`dashboard.html`、`tests/dashboard-dock-lens.cjs`）：
  - **首页外观卡片新增「弱动效模式」开关**：位于首页「外观」卡片（`#theme-card`）主题三段切换下方，持久化至 `localStorage`（`allin_motion_mode`）并在首帧渲染前同步生效避免闪烁；未手动设置时默认跟随系统 `prefers-reduced-motion: reduce`，手动切换后即时生效无需重启；
  - **方案 A 非液态玻璃实底 Dock 栏**：开启弱动效模式后底栏切换为纯色实底圆角浮岛（浅色白底/深色深灰底），彻底销毁并阻止创建 Dock 与治理/路由分段滑块的 WebGL 上下文，隐藏 `#nav-pill` 物理层，改用 `.tab-btn.active` 纯静态圆角浅蓝高亮底块（0 WebGL、0 `rAF` 物理循环、0 Layout/Paint 动效），同时完整保留点按与横滑切 Tab 能力；
  - **全页统一关闭 `backdrop-filter` 与过渡动画**：在 `<head>` 首帧脚本桥接 `matchMedia('(prefers-reduced-motion: reduce)')` 使全页 40+ 处 JS 动效同步受控，配合 `html[data-motion="reduced"]` 统一关闭顶部栏、弹窗、半屏选模抽屉与卡片的 `backdrop-filter` 模糊及 CSS/WAAPI 过渡动画，兼顾低配安卓机流畅度与明暗主题可读性。
- **构建 241 · 修正 240 的 TBDR 清屏回读与中途降级跳变，实现 Dock GPU 耗时实测断崖下降**（`dashboard.html`、`tests/dashboard-dock-lens.cjs`）：
  - **恢复全屏硬件 Fast Clear（`LOAD_OP_CLEAR`）+ 仅保留顶点 `uQuadBounds` 紧致裁框**：移除 240 在开启 `gl.SCISSOR_TEST` 下做局部 `gl.clear()` 导致移动 TBDR/ANGLE 触发 `LOAD_OP_LOAD` 显存回读的反优化；保留 `antialias: false`、DPR 1.5 封顶、`mediump` + 7-tap 降采、`::before` 毛玻璃层解耦（`blur(12px)` 无 `grayscale(1)`）与紧致顶点裁框，同机实测 GPU 中位耗时由 `8ms` 降至 **`1ms`（-87.5%）**，纯拖动 GPU P90 由 `18ms` 降至 **`10ms`（-44%）**；
  - **移除飞行中途触发样式跳变的自动降级与缺 `fill` 的 `playDock` 延迟**：消除混合切页场景下中途切换 DOM `.nav-pill` 引发的 105ms 长帧。
- **构建 240 · 液态玻璃 Dock 栏 Android WebView 渲染管线全套深度优化**（`dashboard.html`、`tests/dashboard-dock-lens.cjs`）：
  - **解耦毛玻璃合成层 & 降低高斯模糊带宽**：将 `.liquid-glass .nav-tabs` 的 `backdrop-filter` 迁移至独立底层伪元素 `::before`（`z-index: 0; transform: translateZ(0)`），与 `z-index: 4` 的每帧 WebGL 画布彻底解耦为平级兄弟合成层，避免水滴重绘污染父层 Backdrop Filter RenderPass；浅色/深色模糊半径由 `21px` 收口至 `12px`，深色模式移除昂贵的 `grayscale(1)` 双滤镜，保留减透明模式完整回退；
  - **WebGL 内核极限提速 & DPR 1.5 封顶**：关闭对解析 SDF 零收益却消耗 4× 带宽的硬件 `antialias`（MSAA）；启用 `powerPreference: 'high-performance'`；WebGL 舞台 DPR 封顶至 `1.5`（像素量降约 44%）、图集 DPR 收口至 `2`；片元着色器改 `mediump`（仅像素坐标保留 `highp`），`sampleFrostedDock` 改 5-tap 十字核、`sampleDispersionDock` 合并为 1-tap（单像素采样由 13 次降至 7 次）；
  - **局部脏矩形 `SCISSOR` 清屏 + 顶点精确裁框 + 零冗余状态写入**：舞台模式按「上帧 ∪ 本帧」紧致包围盒局部 `gl.scissor` 清屏并用 `uQuadBounds` 仅光栅化本帧透镜+阴影区域（减少约 75% 无效片元着色），初始化阶段一次性绑定 `useProgram`/`uAtlas`/`uSegMode`/`clearColor`，缓存 `data-lens-gl` 与主题态并跳过静止重复渲染；
  - **切 Tab 主线程错峰 & 帧率自适应降级**：移除全页 `:has(#tab-providers.active)` 选择器（复用已有 `body[data-active-tab="providers"]`）、为 `.tab-pane` 加 `contain: style`、`playDock` 使用 `delay: 16` 错开水滴起飞首帧与页面淡入；在 `tick()` 内置帧时探针，若连续 10 帧窗口内 `>= 6` 帧耗时 `> 28ms`（排除后台切回 `> 140ms` 尖峰），自动平滑降级为轻量纯 GPU `translate3d` DOM 水晶胶囊保障中低端机流畅。
- **构建 239 · 根治「账号路由」展开后详情页每 3 秒周期性抽动**（`dashboard.html`、`tests/dashboard-account-routing.cjs`）：
  - `applyProviderView()` 引入精确 DOM 渲染签名 `info._detailSig`（覆盖视图态、供应商元数据、账号/Key/模型计数、路由策略、写入/未知态及卡片可见态），在 `loadConfig()` 每 3 秒后台轮询且配置无变化时直接跳过 `#provider-detail-info` 的 `replaceChildren()` 整块销毁重建（同时在列表页不再对隐藏详情区空转重绘），消除周期性布局抖动与多余 `/api/providers/account-routing` 请求；
  - `renderAccountRouting()` 增加自包含依据文案缓存 `_basisCache`，即使真实配置变更触发重绘也能保留上次文案占位不缩回 1 行「正在读取分配依据…」，彻底消除高度跳变。
- **构建 238 · 账号路由三策略（轮流使用 / 用量均衡 / 到期优先）全链路修复与实机闭环**：
  - **【P1】根治 `WorkBuddy` / `WorkBuddy AI` 刷新余额后额度缓存立即被 `sync-models` 秒杀回退**（`GatewayServer.java`）：将 `routingSeat()` 指纹由无序整对象哈希 `routingHash(a.toString())` 改为固定字段序确定性编码 `routingSeatFingerprint()`（按供应商、槽位 ID、启用态、作用域及稳定身份字段计算；无稳定身份的静态 Key 槽位则纳入凭据材质），彻底消除 `sync-models` 写回 `modelMeta.catalogObservedAt`、OAuth 短期令牌滚动、改备注及私有 `JSONObject` 无序 `HashMap` 桶重排导致的缓存误失效，同时严守换号/换站/禁用/静态 Key 换票立即失效的安全边界；同步让 `GET /api/providers/account-routing` 兼容对象数组与逐账号 `models` 提取参考模型；
  - **【P1】修复「到期优先」在剩余额度全为跨周期额外积分（`outlasts == left`）时的零压力误判**（`AccountRoutingPolicy.java`）：`pressure()` 仅在 `resetShare > 0` 时计算重置压力，同时收紧 `select("pace")` 与 `basis(..., "pace")` 为严格 `p > 0`，避免 0 份额即将作废的账号被误判为 `expiry` 胜出压过余量更高的账号；
  - **【P2】ZCode 赠送额度路径接入账号路由与 3+ 账号故障切备策略排序**（`GatewayServer.java`、`AccountRoutingPolicy.java`）：`tryZCodeGiftOpenAI()` 在多赠送号时按 `routingAccountIndex()` 确定起始轮转/优选顺序（环绕遍历、100% 保持既有冷却与付费隔离红线）并补齐 `beginUsage(..., acc)` 账本归因与 `accountRoutingLease` 结算；新增只读无副作用的 `AccountRoutingPolicy.orderCandidates()`，使 3+ 账号在 `usage`/`pace` 模式下故障切换优先按次优顺位接替；
  - **【P2】前端账号路由依据联动、选中态视觉增强与数字重置时间戳格式化**（`dashboard.html`）：在 `renderAccountRouting()` 暴露防乱序的 `_refreshBasis()` 钩子，点「刷新倍率与额度」成功后自动刷新已展开面板的「当前依据」文案；在液态玻璃明/暗主题下为 `.account-routing-settings` 选中策略按钮提供高对比度主色高亮；对数字型毫秒/秒 `resetAt`（如 WorkBuddy 重置时间）转为本地可读日期显示（保留字符串型 ISO 原样兼容既有契约）。
- **构建 237 · 四路并行全量代码深度审查 21 组真实缺陷彻底收口（覆盖 P0/P1/P2）**：
  - **【P0】ZCode 过期 JWT 与 `paid-only` 隔离漏口彻底闭合**（`GatewayAccessCatalog.java`、`GatewayServer.java`）：统一 `zcodeHasExplicitPaidCredentials()` 严守「只要池内存在无 `plan` 的 `jwt` 会话账号且无明确非空 `plan` 账号，无论 `jwt` 是否过期或伴随 `pat`/`keys`，均恒保 `giftOnly = true` 绝不暴露 `paid-only` 模型」；汇总全部未过期会话账号 `allowedModels`；`tryZCodeGiftOpenAI()` 在全部 `jwt` 已过期且无显式付费凭证时直接返回 401 需重登绝不静默滑入 Coding Plan；混池中免费号 `3012` 冷却不再误杀明确付费模型；
  - **【P0】`PendingRotation` CAS 冲突误删新票 & Cline/Trae 并发 401 连环烧票 & WorkBuddy 断流/本地过期围栏修复**（`GatewayServer.java`、`WorkBuddyAuth.java`、`TraeAccounts.java`、`TraeControl.java`）：`store.commit` 与 Cline CAS 冲突时若 `sameRefreshGeneration` 仍一致则保留 `rememberPendingRotation` 绝不销毁新票；Cline/Trae 401 强制刷新补齐 `failedAccess`/`failedToken` 并发去重；`WorkBuddyAuth.Failure` 新增 6 参构造器，读响应中途断流不再误标 `transientEdgeRefusal` 释放围栏，本地时钟预检未发包（`notSent=true`）优先放行不再误写死永久 `SPENT(s)`；
  - **【P0】`ResponsesBridge` 流式缓冲防 OOM 与 `ContextGuard`/`AnthropicBridge` 32 位截断绕过根治**（`ResponsesBridge.java`、`ContextGuard.java`、`AnthropicBridge.java`）：`chatStreamToResponses` 对正文/思考/拒答与工具缓冲实施统一 `8 MiB` 上限并在终态/`close()` 清空，`responsesStreamToChat` 终态补调 `in.releaseBudget()`；`ContextGuard.applyOutputCap` 改用 `parseSaturatedLong` + `isNull` 判定封堵超大整数（如 `4294967297`）32 位截断与 `null` 绕过，`AnthropicBridge` 同步饱和夹紧 `max_tokens`/`budget_tokens`；
  - **【P1】`BoundedResponse` 消除 `GZIPInputStream` 逐字节读取性能灾难 & 网络代理/DNS 加固**（`BoundedResponse.java`、`NetworkPolicy.java`、`BoundedDns.java`、`CodexHttp1Connection.java`）：跳过 `InflaterInputStream` 的 `available()` 1 字节钳制消除多 MB gzip 响应百万次循环读取；HTTP `CONNECT` 改用 `Math.min(connectDeadline, now + readMs)` 共享连接预算，SOCKS 握手前设 `SO_TIMEOUT`，`connectTunnel` 支持活跃 socket 注册使 `CodexHttp1Connection.disconnect()` 可立即中断握手；`BoundedDns.resolve` 严格校验 IPv4 `0..255` 防 `999.999.999.999` 绕过限时 DNS 池；
  - **【P1】通知栏 `PendingIntent` `3426` 撞号、可选 FGS 升级残留错误与 `RootKeepAlive` FBE Direct Boot / 竞态修复**（`GatewayService.java`、`KeepAliveScheduler.java`、`RootKeepAlive.java`、`MainActivity.java`、`AccountTransferController.java`）：通知栏「自检 / 恢复」迁至独立 `requestCode = 3427`；可选 FGS 类型升级失败恢复 `foregroundStartError`/`errorType` 且不写 `recordStartRestricted`；`service.sh` 兼容 FBE Direct Boot 等待解锁（上限 600s）并传 `--user`；`startWatchdogLocked`/`stopWatchdogLocked` 在 `DESIRED_LOCK` 内推进序号防旧异步任务覆写 `desired=0`；`find_pkg_pid` 补 UID 校验、v1 freezer 支持 `/frozen*` + `freezer.state`、`NO_MODULES_DIR` 改 `exit 20` 防误重跑、`applyAllLocked` 后续步骤改短超时；`MainActivity` 补 `onJsAlert`/`onJsConfirm`/`onJsPrompt` 存活守卫与 `onDestroy` 清理、`stopGatewayService()` 补 `KeepAliveScheduler.cancel`、CSV 补 `content://` 校验；`AccountTransferController` 统一 `showDialog` 异常保护与分屏豁免；
  - **【P1】Qoder 额度 401 续期 409、Antigravity 同步/配置停用漏口、Doubao 非 2xx 删 Cookie、CatPaw 围栏与多块丢失、CommercialKeyPool 精准冷却与前端修复**（`GatewayServer.java`、`AntigravityAuth.java`、`DoubaoWorkAuth.java`、`ZCodeGift.java`、`CatPawToolBridge.java`、`CatPawAuth.java`、`CommercialKeyPool.java`、`SamplingParamCompat.java`、`CustomMessagesCacheAccounting.java`、`QoderCheckin.java`、`WorkBuddyChatSignatures.java`、`AllInClientHandler.java`、`AllInRawHeaderInputStream.java`、`dashboard.html`）：`billingAdoptRefresh` 补 Qoder 轮换字段；`sync-models` 403 ToS 入库停用 + `fetchModels` 401/403 立即终止 `tiers` 循环 + `POST /api/config` 对账停用态；Doubao 仅 2xx 吸收 Cookie、写盘前校验 `hasSessionCookie`、移出 `accountLock`、补 CRLF 与多日期格式；`probeZCodeGift` 透传 `stableAccount`；CatPaw 混排围栏兼容嵌套 ```` ``` ```` 且 `parseTurn` 单帧累加多 `text` part；`CommercialKeyPool` 单模型 `overloaded` 走 `KEY_MODEL`、402+泛词不冷整站、403 欠费切健康 Key；`SamplingParamCompat` 扩展互斥正则、`CustomMessagesCacheAccounting` 兼扣 `cacheWrite`、`WorkBuddyChatSignatures` 修正 `/32` 堆预算、帧层拒 `HTTP/1.0 + chunked` 与重复 `Host`、`pendingContinue` 跳过 50ms drain；`dashboard.html` 过滤过期 Qoder 专属包并禁进进度条、补 Antigravity 序号防覆写与 ZCode 领礼包防连点。
- **构建 236 · 发版前对抗式终审 1 项 P0 死锁 + 5 项 P1/P2 高危缺陷彻底闭合**：
  - **【P0】消除 `addCodexAccount` 全局锁 AB-BA 死锁与 20s 持锁网络 I/O**：`GatewayServer.addCodexAccount()` 改为三段式锁边界——仅账号持久化与最终目录提交持 `GatewayServer.this`，将 `fetchCodexCatalog(info)` 彻底移至锁外执行，杜绝与并发 Codex 刷新（`CodexAuth.REFRESH_LOCKS -> refreshCommit(GatewayServer.this)`）形成 AB-BA 死锁及阻塞全网关读写；
  - **【P1】Codex `beforeRefresh` 补写 `pendingRotation` 后同步更新 `expected[0]` 并短路重复换票**：`CodexAuth.RefreshGuard` 返回布尔短路信号，`finishCodexPendingRotation()` 补写落盘成功后同步刷新闭包 `expected[0]`；若新 `access` 已进入安全有效窗口（且非 `unauthorized_recovery`）直接短路返回不发起多余远端换票，后续真正换票 `R2 → R3` 的 CAS 也能精准通过不丢新票；
  - **【P1】`TokenMaintenance` 恢复对 `hasPendingRotation` 账号的后台指数退避补写**：`scheduledTokenDeadline()` 对内存中存在待落盘新凭据的账号豁免围栏与预算限制返回 `0L`（立即到期），`refreshScheduledToken()` 为 WorkBuddy / Qoder / Cline / Raccoon / MiniMax 补写路径开启指数退避重试（MiniMax 直接走 `finishMiniMaxPendingRotation` 零网络补落盘），消除待机 LMK 回收丢失已旋转新票的风险；
  - **【P1】`BackupActivityController` 弹窗存活守卫与 `Throwable` 清理**：新增 `uiAlive()`（`!destroyed && !isFinishing() && !isDestroyed()`）并在所有 `dialog.show()` 与 UI 回调加守卫及 `try/catch`，彻底消除后台解密期间退页面引发 `WindowManager.BadTokenException` 崩溃；后台任务 `catch (Throwable)` 确保 OOM 时仍安全释放 `busy` 与 `FLAG_SECURE`；
  - **【P1/P2】SAF 配置变更重建回收、三文件流严格互斥与 `bridgeAllowed()` 对齐**：`AccountTransferController` 新增 `restoredPending` + `onActivityResumed()`（由 `MainActivity.onResume()` 触发）回收孤儿重建态防止 `busy`/`FLAG_SECURE` 永锁；`MainActivity` 为 CSV 与加密备份重建中断补齐清晰 Toast 提示、补齐账号迁移/加密备份/CSV 三者完整互斥与 `Error` 兜底，并为 `onRequestPermissionsResult` 与 `notifyCsvExportResult` 补齐 `bridgeAllowed()` 校验；
  - **【P2】ZCode 混池模型暴露与 OpenAI 通道 PAT 驱逐**：`GatewayAccessCatalog` 与 `/v1/models` 均过滤过期 JWT 并在存在明确非空 `plan` 账号时解除 `giftOnly` 遮蔽（继续严守 `keys` / 无 `plan` PAT 账号的 `paid-only` 隔离红线）；OpenAI 通道 `ZhipuEnvelope.adapted` 映射 401/403 时同步调用 `ZCodeAuth.evictProjectToken`。
- **构建 235 · 账号导出请求码撞车根治与 234 双轮审查边界全闭合**：
  - **【P0】账号导出功能彻底修复（消除请求码撞车导致的首次空文件与二次点击无反应）**：`MainActivity.REQ_EXPORT_CSV` 由与 `AccountTransferController.EXPORT_DOCUMENT` 冲突的 `29201` 迁至独立请求码 **`29301`**（与加密备份 `29101/29102`、账号文件迁移 `29201/29202` 分百段彻底隔离），修复首次账号导出回调被 CSV 分支截胡、SAF 生成 0 字节空文件且 `AccountTransferController.busy` 永久卡死导致二次点击按钮无任何反应的致命 Bug；同步在 `MainActivity.openAccountTransfer` 补齐 `accountTransferController.busy()` 明确 Toast 提示，并新增全工程 Activity 请求码全局唯一性静态回归断言永久防复发；
  - **Codex 待落盘轮换守卫统一覆盖全入口（含额度查询与云端目录同步）**：`CodexAuth.SignInInfo` 新增 `beforeRefresh` 前置检查回调并由 `GatewayServer.bindCodexPersistence()` 自动挂载，在 `CodexAuth.refreshToken()` 发包前统一执行待落盘复核与拒绝重放，将 `fetchUsage`（`/api/codex/usage` 与计费面板）及 `syncModelsStrict`（目录同步与新号入池）全部纳入同进程防重放边界（注明：`PendingRotation` 为同进程内存保护；若本地存储持续只读/损坏并伴随进程重启，重启后需重新登录）；
  - **Doubao `Set-Cookie` 对齐 RFC 6265 §5.3 `Max-Age` 优先语义**：修复 `DoubaoWorkAuth.isExpiredSetCookie()` 按属性出现顺序判断的规范缺陷，改为完整扫描属性——只要存在合法 `Max-Age` 即以 `Max-Age <= 0` 裁定（忽略 `Expires`），仅在无合法 `Max-Age` 时按 `Expires <= now` 裁定；
  - **MiniMax 清理异常可观测**：`GatewayServer.refreshMiniMaxLease()` 在 `!mmRotated && ticket[0] != null` 执行 `miniMaxJournal().abandonUnsent(ticket[0])` 失败时输出脱敏告警日志 `Log.w("Magpie", "MiniMax journal abandonUnsent failed")` 不再静默吞错；
  - **文档与行为边界精确对齐**：同步更新 `docs/network-configuration-acceptance.md` 中 `NetworkPolicy.select()` 对平台选择器返回 `DIRECT`/`HTTP`/`SOCKS` 的放行口径（区分「允许类型」与真实设备环境可达性）；同时明确方案 B 受控恢复试探边界——「最多 1 次」严格约束所有非回滚应答与崩溃/中断路径，而明确未发包（`notSent`）及边缘瞬时拒收（`408/429/5xx`）允许按 `attemptId` 回滚 `s → u`。
- **构建 234 · 第三方双遍静态审查 6 处 All In 精准加固收口**：
  - **A2 · 方案 B 受控单次恢复试探改写前落盘（Write-Ahead `u → s`）**：新增 `GatewayServer.beginPlanBRecoveryProbe()` 并扩展 `FenceReservation`（`isProbe`/`previousOwn`），为 `workbuddy`、`workbuddy-ai`、`qoder_cn`、`cline`、`raccoon` 统一在真正发出 1 次受控恢复试探前原子把磁盘围栏由 `u` 升格为 `s`（`FENCE_SPENT`）并 `fsync` 落盘，彻底封堵探针中途进程崩溃、LMK 强杀、重启或 1024 槽 LRU 淘汰导致试探次数被重置重放；仅在明确未发包（`notSent`）或瞬时边缘拒收（`408/429/5xx`）时经 `releaseReservedRefreshFence(reservation)` 按 `attemptId` 精准回滚 `s → u`，成功路径经 `resolveRefreshFence()` 同步清理内存标记；
  - **A3 · MiniMax 未轮换但本地写盘失败的日志残留修复**：`GatewayServer.refreshMiniMaxLease()` 的 `IOException` 分支在 `!mmRotated && ticket[0] != null` 时调用 `miniMaxJournal().abandonUnsent(ticket[0])`，消除本地配置写失败导致未轮换 `refresh_token` 被 `MiniMaxRefreshJournal` 永久锁死；
  - **A4 · Codex 待落盘 `PendingRotation` 重放防线**：`finishCodexPendingRotation()` 在再次写盘失败时仍把 `pending.candidate` 写回内存 `info`（未过期访问令牌可继续服务前景请求），并新增 `codexRefreshTokenGuarded()` 守卫全部 6 处 `CodexAuth.refreshToken(...)` 入口——在仍存在未落盘待提交轮换时直接抛出 `CodexAuth.RefreshCommitFailure`，绝不重放已消费的旧 `refresh_token`；
  - **A5 · Doubao `Set-Cookie` 删除语义、外域过滤与落盘告警**：`DoubaoWorkAuth.mergeSetCookies()` 新增 API 24 兼容的 `isForeignCookieDomain()`（仅放行 `doubao.com` / 回环域）与 `isExpiredSetCookie()`（空值、`"deleted"`、`Max-Age <= 0` 或过期 `Expires` 均精确删除已有同名键，不再被空值早退保留旧脏 cookie）；`GatewayServer.absorbDoubaoSetCookies()` 落盘失败输出脱敏告警日志；
  - **A1 收紧 · MiniMax 与 Raccoon 非鉴权 4xx 精确边界**：`MiniMaxAuth.refreshChecked()` 仅把 HTTP `408/429/5xx` 及明确瞬时 OAuth 错误码（`temporarily_unavailable`/`server_error`/`rate_limit`/`rate_limit_exceeded`/`too_many_requests`/`service_unavailable`/`busy`）归为 `TRANSIENT_REFUSAL`，其余非鉴权 4xx（如 `400 invalid_request`）归为 `OUTCOME_UNKNOWN` 保围栏；`GatewayServer.settleRaccoonHttpResponse()` 仅在 HTTP `408/429/5xx` 释放当次 `FenceReservation`，`403/404`/通用 `400` 及未知非零业务 `code` 一律保留围栏不再盲目释放；
  - **B3 · `NetworkPolicy.select()` 放行 `Proxy.Type.SOCKS`**：修复 Build 230 在 `connectTunnel()` 补齐原生 SOCKS 握手后 `select()` 仍仅放行 `DIRECT`/`HTTP` 导致系统 SOCKS 代理（如 Clash/v2ray）无法触达的阻断。
- **构建 233 · 交付前对抗式二次复核 10 项高危/边界缺陷彻底收口**：
  - **消除 `TokenMaintenance` 30 秒空转与一次性凭据狂刷**：`TokenMaintenance.AttemptFailure` 新增 `revisionOverride` 字段，修复 `trae-cn` 写入并回滚 `"refreshState":"pending"` 推进 `accountRevision` 导致 2m→30m 指数退避被每 30 秒清零死循环的高危耗电 Bug；为全部纳管供应商增加提交后仍临期（`deadline <= now`）与 `unchanged` 指数退避防护；`Cline`/`Codex` 后台刷新先完成 `PendingRotation` 补写再复查 `requireCurrent()` 避免重刷已到手新票；补齐 `MiniMaxLifecycle.Unavailable` 与 `CodexAuth.RefreshCommitFailure` 分类捕获；
  - **Qoder 并发双发与 Raccoon 方案 B 探针闭环**：`syncQoderCatalog()` 刷新段纳入 `qoderReloginLock`（严守 `qoderSyncLock → qoderReloginLock → GatewayServer.this` 单向锁序）并先执行 `finishQoderPendingRotation(id)` 复核最新代次，杜绝与前台 401/后台保活并发双发同一枚一次性 `refresh_token`；`settleRaccoonHttpResponse()` 对 HTTP 200 且 `code==0` 但缺失可用 `access_token` 的响应立即升格 `SPENT(s)` 且绝不清除恢复试探配额；
  - **MiniMax / Doubao / Copilot / Codex 边界加固**：`refreshMiniMaxLease()` 写盘成功后用独立 `try/catch` 隔离二次 `syncDirectory()` IO 异常，杜绝误毒化刚落盘的有效新凭据；`forwardDoubaoWork()` 将 `streamStarted = true` 移至 `live.prime()` 之后恢复 SSE 首帧 `710012000`/`710012001` 同池切号，并克隆账号快照杜绝 `absorbDoubaoSetCookies` 并发修改活 `configJson` 对象；`forwardTranslatedResponses` 与 `forwardNativeResponses` 在 Copilot 401 重试前清空 `out.body`/`out.retryAfter`/`out.response`/`out.status` 消除脏字段残留；`AccountTransferCodec` 支持导入标准 Codex `auth_mode: "apikey"` + `OPENAI_API_KEY`。
- **构建 232 · 构建 231 对抗式复核全部 4 项 P0 回归修复、全供应商方案 B 泛化与后台保活全覆盖**：
  - **Trae CN（补齐设备绑定主路径瞬时 HTTP 容错 + 401 单次强制刷新重试）**：`TraeAuth.bindDevice()` 遇 HTTP `408/429/5xx`（无明确业务拒收码）改为抛出 `transient_http`（不置 `bindingRejected`，不误写 `"refreshState":"pending"` 永久死锁）；`TraeAccounts.lease()` 将 `invalid_device`/`device_proof_failed`/`enterprise_unsupported` 纳入零字节未发包安全回滚，并新增 `force` 强制刷新重载；`forwardTrae()` 遇 HTTP 401 时执行 1 次强制续期并重发（离线测试桩无 `TraeAuth.fixtureBase` 时严格禁外拨）；
  - **Codex（修 `bindCodexPersistence` 补写后快照过期竞态 + `auth.json` 导入字段 + 5 分钟临期兜底）**：`bindCodexPersistence()` 改为先执行 `finishCodexPendingRotation()` 再从最新 `configJson` 快照 `expected[0]` 并同步回写 `target.account`/`target.apiKey`，杜绝补写 `gen2` 后下一次刷新 CAS 报错丢失 `gen3`；`AccountTransferCodec` 补齐 `last_refresh`（ISO-8601/时间戳）→ `lastRefresh` 映射与 JWT `expires` 自动派生；`forwardCodex` 与 `handleCodexNative` 在 5 分钟临期主动刷新遭遇非 `signInGone` 瞬时失败且当前 `accessToken` 未过期时优雅降级放行；
  - **商汤小浣熊 Raccoon（消除锁外删 `SPENT(s)` 竞态 + 透传 `RefreshBlocked`）**：移除 `ensureRaccoonToken()` 锁外读取 `preRefresh` 并调用 `resolveRefreshFence()` 的竞态分支，改为在 `AccountTokenCoordinator` 条带锁内的 `raccoonRefreshPost()` 中对精准持有的 `wireRefresh` 同步结算 HTTP 响应（鉴权拒收/空 200 标 `SPENT(s)`，瞬时拒收仅撤销当次 `FenceReservation`）；新增 `releaseUnknownRefreshFence()` 严禁误删 `SPENT(s)`；`RaccoonRefreshService` 直接原样重抛 `GatewayServer.RefreshBlocked` 不再二次包装；
  - **ZCode（修跨账号 429 冷却丢失泄漏至付费 Coding Plan）**：`tryZCodeGiftOpenAI()` 在循环遍历多 Session 账号时持久化首个 `firstGiftHold` / `firstModelQuotaHold`，避免后继账号不支持该模型时覆盖前号冷却而静默滑入付费 Coding Plan；
  - **方案 B 受控单次恢复试探推广至 Qoder / Cline / Raccoon + 后台 `TokenMaintenance` 全面纳管**：
    - `planBRefreshBlockedByFence()` 统一覆盖 `workbuddy` / `workbuddy-ai` / `qoder_cn` / `cline` / `raccoon`：已消费 `SPENT(s)`（含导入保护 `spent`、明确鉴权拒收、Qoder/Raccoon 200 响应体不完整或不可读）与损坏围栏永远 0 重放严格阻断；仅对纯传输层发后断流遗留的 `UNKNOWN(u)` 放行最多 **1 次**受控恢复试探（成功救活，二次未知失败或崩溃立即永久升格 `SPENT(s)`）；
    - `TokenMaintenance`（受 Android Doze 门禁控制）新增纳管 **`qoder_cn`**（读取 `expiresAt` - 10m）、**`trae-cn`**（`expires` - 10m，跳过非空 `refreshState`）、**`cline`**（`expires` - 10m，跳过 `api`）与 **`raccoon`**（`expires` - 5m，仅 OAuth/browser），消除全员隔夜闲置过期；
  - **MiniMax / Doubao / Cline / Copilot / CatPaw / Loomy 边缘收口**：
    - **MiniMax**：`MiniMaxAuth.refreshChecked()` 将非鉴权 HTTP 400（如 `rate_limit_exceeded`）归为 `TRANSIENT_REFUSAL`（继续严守 `invalid_grant`/`401`/`403` 为 `EXPLICIT_REJECT`）；`refreshMiniMaxLease()` 接入 3 次写盘重试（`persistMiniMaxConfigWithRetry`）+ `PendingRotation`（`finishMiniMaxPendingRotation`）与 10 分钟临期瞬时失败未过期兜底；
    - **Doubao Work**：登录核验 `verifyAndBuildAccount()`、目录同步 `syncCatalog()`、风控探针 `probeChallengeIfDue()`、图片上传 `DoubaoWorkImage.upload()` 及后台删会话 `deleteConversationOnWorker()` 全链路接入 `Set-Cookie` 增量合并回写；`forwardDoubaoWork()` 新增 `streamStarted` 守卫，严禁流式中途 401 误切号；
    - **Cline & GitHub Copilot**：`prepareDeferredAccount()` 接入 Cline 未过期兜底，`refreshClineAccount()` 对明确 `SIGN_IN_REQUIRED` 返回清晰重登提示并新增 `force` 重载，聊天路径补齐 Cline 401 单次刷新重试；GitHub Copilot 在 `forwardNativeResponses` 与 `forwardTranslatedResponses` 双 Responses 路径同步补齐 401 单次刷新重试；
    - **CatPaw & Loomy**：`CatPaw` `/api/auth/catpaw/add` 将 `currentUser` UID 回填迁至后台守护线程（不阻塞入池 HTTP 响应）；`Loomy` `saveLoomyAccount()` 按 `uid` 原位重登覆盖时同步清理残留 `off` 与 `status`。
- **构建 231 · 全平台 15 个可登录供应商防隔夜掉线与防永久误锁统一治理（同步对齐 `magpie 08a0c64c4 (v0.1.5867)` 与最新 58 包 `@magpie-community` 插件）**：
  - **Qoder CN（解决隔夜必死与 429/5xx 误锁）**：移除 `forwardQoder` 在发包前对 `expiresAt <= now` 的本地 HTTP 400 拦死逻辑，改为提前 10 分钟主动调用 `qoderRelogin` 自动续期（临期瞬时失败且当前票未过期时优雅回退）；`qoderRelogin` / `syncQoderCatalog` 遇 HTTP `408/429/5xx` 瞬时边缘拒收释放预登记围栏、遇 `401/403` 立即落盘 `SPENT(s)`；写盘失败接入 `writeConfigWithTransientRetry` 与 `PendingRotation` 补写；`fetchBillingAllowance` 遇 401/403 同步支持自动续期重查；
  - **Cline（接线 `mayResendSameValue()` 消除 429/5xx 永久锁死）**：`refreshClineAccount` 正式接入 `ClineAuth.RefreshReport.mayResendSameValue()`，遇 `429/5xx` 等 `RETRY_LATER` 释放围栏、遇 `SIGN_IN_REQUIRED` 立即标 `SPENT(s)`；补齐 `writeConfigWithTransientRetry` + `PendingRotation` 写盘兜底；修复 `expires <= 0` 跳过刷新的边界，并为 `/api/cline/usage` 与计费面板补齐前置刷新；
  - **MiniMax Code（对齐 `opencode-minimax-auth 0.2.13` 并消除瞬时拒收双锁）**：服务端 200 OK 省略或未轮换 `refresh_token` 时沿用旧值不再误判未知；新增 `RefreshFailure.Kind.TRANSIENT_REFUSAL`（`408/429/5xx`），释放 `MiniMaxRefreshJournal` 预登记且不毒化 `MiniMaxLifecycle` 内存态；后台维护提前量 `MINIMAX_SCHEDULED_LEAD_MS` 由 2 分钟提至 5 分钟，路由选号受阻时透传 `ROUTE_SIGN_IN_HINT`；
  - **Trae CN（消除 429/5xx 落盘 `pending` 永久死锁）**：`TraeAuth.ordinaryRefresh()` 不再将无效过期时间覆写为 `0`，并将 `408/429/5xx` 归类为 `transient_http`；`TraeAccounts.lease()` 对 `transient_http` 原子回滚 `"refreshState":"pending"`、不隔离并在当前 JWT 未过期时优雅放行；`fetchTraeAllowance` 改为先走 `traeControl().lease()` 自动续期；
  - **Codex（修 401 复读旧票与 `idToken` 误算过期 + 8 天保活）**：`CodexAuth.decodeJwtPayload` 改为纯 Java API 24 兼容 Base64URL 解码；`extractAccessExpiresAtMs` 优先取 `accessToken` JWT `exp` 再回退 `expires_in` / `idToken`；`forwardCodex` 与 `handleCodexNative` 在请求前与 401 恢复时重载 `configJson` 最新账号（并发已刷新则直接复用，刷新后同步更新 `target.account` 杜绝重发旧票或重放旧 `refresh_token`）；`bindCodexPersistence` 接入 3 次写盘重试与 `PendingRotation` 内存兜底，并在 `TokenMaintenance` 接入 8 天长周期闲置保活；
  - **商汤小浣熊 Raccoon（修 429/502/503 永久锁死围栏）**：`ensureRaccoonToken` 遇非鉴权失效（`!failure.expired`）释放围栏、遇鉴权失效标 `SPENT(s)`，写盘改用 3 次重试 + `PendingRotation`；`addRaccoonOAuthAccount` 补齐清旧围栏，`prepareRaccoonAccount` 支持临期瞬时失败回退未过期 `access`；
  - **豆包工作 & DeepSeek Web（`Set-Cookie` 续期回写与 401 同池切号）**：`DoubaoWorkAuth` 补齐响应头 `Set-Cookie` 增量合并（`mergeSetCookies`）并在对话/额度请求后原子回写持久化；`forwardDoubaoWork` 仅对未输出前的 `signInExpired`（401/`710012000`/`710012001`）、`forwardDeepSeekWeb` 仅对非流式明确 HTTP 401 放开多号池切号（`400/403/429/5xx` 仍严守单次不重放）；
  - **GitHub Copilot / ZCode / WorkBuddy / Antigravity / Loomy / CatPaw 统一收口**：
    - `CopilotAuth` 解析 `Retry-After` / `X-Ratelimit-Reset` / ToS 403 冷却并由 `TokenMaintenance` 遵守，同时为聊天与原生 Responses 补齐 401 刷新重试；`ensureStoredToken` 临期瞬时失败回退未过期 `access` 推广至 Antigravity 与 Copilot；
    - `ZCodeAuth.resolveAccountKey()` 修复生产路径 `callEnvelope` 包装 `Exception` 导致 PAT 退避死代码问题；新增 API 24 兼容 `isJwtExpired`，`zcodeSessionAccount`/`tryZCodeGiftOpenAI` 跳过已过期 JWT 并在 Gift 401 时优雅回落 Coding Plan；`AccountTransferCodec` 补齐上游 PAT `loc`/`bizToken` 解包；
    - `WorkBuddyAuth.Failure.transientEdgeRefusal` 补齐 HTTP `408/500/504`，防止 500/504 把方案 B 探针误升为永久 `SPENT(s)`；
    - `Loomy` 短信重登按非空 `uid` 原位覆盖旧槽位且计费面板对 `020002/100002` 返回 `sign_in_required`；`CatPaw` 手动入池尽力补拉核验 `uid`。
- **构建 230 · WorkBuddy 隔夜掉线根治（方案 B，全面对齐手机端网络/Doze 特性并守住已消费防重放红线）**：
  - **前后台续期解耦 + Android Doze 门禁**：`WorkBuddyAuth.scheduledDeadlineMs()` 将后台 `TokenMaintenance` 兜底窗口由每 20–24h 调整为距到期 `≤ 10 天`（`AHEAD_MS + 0~4h 抖动`），彻底消除手机夜间息屏 Doze 期间批量刷新撞网；前台活跃使用（对话/查额度）仍保持 `24h` 滚动续期；`GatewayService` 新增 `PowerManager.isDeviceIdleMode()` 门禁并监听 `ACTION_DEVICE_IDLE_MODE_CHANGED` / `ACTION_SCREEN_ON` 在退出 Doze 或亮屏后自动唤醒调度；
  - **围栏精准分流与 `u` 未知态受控单次救活（方案 B）**：
    - 边缘明确瞬时拒收（`HTTP 429 / 502 / 503` 且无 `12153` / `invalid_grant`）释放预登记围栏并走指数退避，不再永久锁号；
    - 上游明确拒收（`HTTP 401 / code 12153 / invalid_grant`）立即升级为永久 `SPENT(s)`，零无效重试；
    - 仅对 WorkBuddy 放开非 `SPENT(s)` 的 `UNKNOWN(u)` 围栏（含旧版本遗留被夜间超时误锁的 `u` 记录）最多 **1 次**受控恢复试探：成功即救活、遇 `429/502/503` 不消耗配额、二次未知失败或 `401/12153` 永久升级 `SPENT(s)`；已确认消费的 `SPENT(s)` 与损坏围栏、以及 Cline/Qoder/MiniMax 等其他供应商围栏 100% 保持严格 fail-closed 不变；
  - **写盘瞬时失败不丢新凭据**：修复 `GatewayServer.commit` 中 WorkBuddy 写盘瞬时失败直接抛出 `refreshOutcomeUnknown` 丢弃已到手新 token 的缺陷，改为先记旧值 `SPENT(s)` 再通过 `rememberPendingRotation` 留存完整 `tokenFields`（含 `refreshExpiresAt`/`domain`/`tokenType`），磁盘恢复可写后下次使用直接补落盘、零上游重放；
  - **前向刷新降级兜底与精准 401 恢复**：前向刷新非致命失败且 `access` 仍未过期时先放行请求；Chat / Native Messages / 额度查询遇到 401 时通过 `WorkBuddyAuth.isExplicitInvalidToken(wwwAuthenticate, errorBody)` 同时识别响应头 `WWW-Authenticate: invalid_token` 与响应体明确令牌失效词（`invalid_token` / `token expired` / `12153`），既避免手机代理剥离挑战头导致漏刷，又继续屏蔽无关代理裸 401；
  - **移动端刷新网络栈加固**：`NetworkPolicy.connectTunnel` 补齐原生 `Proxy.Type.SOCKS`（`new Socket(proxy)` + 未解析主机名）握手与多 IP DNS 依次回退（最多 4 个地址，修复运营商双栈 IPv6 首 IP 超时），`WorkBuddyAuth.refreshOrigin` 补齐白名单企业云托管域名定向刷新。
- **构建 229 三轮源码审查专项收口（回应 228 增量审查报告中的 All In 真实边界缺口，继续剔除 `A225-03`/`A225-04` 宿主侧条目）**：
  - **Antigravity 主锚点补写/缺省保停用与端点解耦（A225-06）**：`AccountRestStore.antigravityIdentityEquivalent()` 清晰拆分为主身份锚点（`refresh`/`email`/`accountId`/`uid`/`project`/`projectId`/`managedProjectId`/`apiKey`/`key`）、显式端点（`baseUrl`/`endpoint`，严格比对）、认证模式（`authMode`/`type`，仅双侧非空冲突时判不等）与短期令牌（`access`/`token`/`idToken`）。当双方至少存在一个一致的主锚点且所有双侧非空主锚点零冲突时即判定为同一账号，彻底消除「旧备份缺失后来补写的 `managedProjectId`/`project`/`uid` 或新备份首次补写字段时 fail-open 误清 30 天 ToS 停用记录」；单侧锚点彻底丢失、锚点零交集或 `baseUrl` 变更仍正确清零；无任何主锚点的裸令牌历史夹具仍回退比对短期令牌；
  - **WorkBuddy 流式终态验证与多协议非流式校验后提交（A225-07）**：`GatewayServer` 通过 `WorkBuddyChatResponsePolicy.restoreStream` 现有事件观察器把流式 WorkBuddy 的 `AfterToolsMemory` 与延迟兼容记忆提交延后至 SSE 看到合法终态 `finish_reason`（`stop`/`length`/`tool_calls`/`function_call`/`content_filter`）且无 `"error"` 帧、未取消后执行，流式断流/错帧/畸形帧不再污染长期记忆；同步将 Anthropic 与 Translated/Native Responses 的非流式 `commitDeferredCompatMemory` 延后至各自协议校验通过且未取消后提交；
  - **商业密钥池通用 503 包装词不再抢占单模型容量（A225-08）**：`CommercialKeyPool.classify()` 将显式组织/项目共享限流与 `provider outage`（`explicitOrgOrOutage`）从通用 `service unavailable` / `overloaded` 拆出，确保带有 `overloaded_error` / `Service unavailable` 包装词的单模型容量限流正确走 `Scope.KEY_MODEL` 而不误冷整站（无模型限定词时仍走 `Scope.PROVIDER`，显式组织/共享限流仍优先 `Scope.PROVIDER`）；`MODEL_AT_CAPACITY_RE` 扩展支持 `model:` / `model=` 及含 `+`/`@` 的模型名；
  - **面板读超时上界对齐与回归补全（A225-02 / A225-09 / A225-10）**：`dashboard.html` 的 `guardFormValues()` 将读超时钳位到 `[15, 900]` 与后端 `ContextGuard` 完全对称；补齐 `planChatCap` 跨句调用级正反用例及 `renderHomeQuota` 零余额（`'0'`）/无额度分支回归。
- **构建 228 二次源码审查专项收口（回应 227 源码复核 10 项中属于 All In 自身的真实缺口，剔除 `A225-03`/`A225-04` 宿主侧条目）**：
  - **入站存活缓冲区引用释放与峰值语义（A225-01）**：`IngressBody.read()` 在调用 `memory.shrinkTo(finalAllocation)` 前同步将 `wireBytes = null` 与 `decodedBytes = null` 置空，消除未压缩 chunked 路径上 `wireBytes` 与 `decodedBytes` 共享同一数组导致的局部引用残留，并明确注释为解码峰值窗口记账语义；补齐大 `bound`（1 MiB）下 chunked+gzip 与 chunked 明文的精确收缩与零泄漏回归；
  - **Antigravity 持久身份锚点与短命令牌解耦（A225-06）**：`AccountRestStore.reconcileAntigravity()` 将身份键拆分为持久锚点（`refresh`/`refreshToken`/`email`/`accountId`/`uid`/`project`/`projectId`/`managedProjectId`/`apiKey`/`baseUrl`/`endpoint`/`authMode` 等）与短命访问令牌（`access`/`token`/`accessToken`/`idToken` 等）；当任一侧存在持久锚点时仅比对持久身份（邮箱不区分大小写），忽略短期令牌轮换，彻底杜绝「备份恢复含续期后新 access token 的同一账号时误清 30 天 ToS 停用记录」；仅当双侧均无持久锚点时回退比对短命令牌以兼容裸令牌测试夹具；
  - **WorkBuddy 11153 记忆与延迟兼容记忆严格 2xx / 非流式聚合后提交（A225-07）**：`GatewayServer.forwardUnheldAttempt()` 将 `commitDeferredCompatMemory` 与 `workBuddyAfterToolsMemory().remember(...)` 的前置条件收紧为严格 `2xx`（`200 <= statusCode < 300`，排除 `3xx` 重定向）且 `!request.isCancelled()`；WorkBuddy 非流式路径进一步延迟至 `aggregateWorkBuddyChat` 返回 `agg.ok` 后再提交，杜绝 200 SSE 中途错帧或截断导致聚合失败却提前写入长期记忆；
  - **商业密钥池模型级容量匹配补全（A225-08）**：`CommercialKeyPool` 的 `MODEL_AT_CAPACITY_RE` 支持单引号、双引号及反引号包裹的模型名（如 `Model 'claude-3-7-sonnet' is currently at capacity` / ``Model `gpt-5` is at capacity``），并补充 `requested model`、`model_at_capacity`、`model_capacity_exceeded` 归类为 `Scope.KEY_MODEL`；
  - **面板关闭态、单位与空值回退提示打磨（A225-05 / A225-09 / A225-10）**：`dashboard.html` 的 `renderGuardStatus()` 在 `enabled === false` 时明确渲染「上下文保护 已关闭」（附单请求入站上限与读超时）而不再误标「当前生效」；首页总览单位由「积分」细化为「常规积分」；上游读超时标签明确标示「上游读超时 (秒，留空=默认180)」；补齐 `ContextLimitRetry.planResponsesCap`/`planAnthropicCap` 跨句调用级测试与 `renderHomeQuota` 真实 DOM 回归。
- **构建 226–227 专项精准收口与二次复核加固（回应 225 源码复核的 8 项 All In 自身有效问题 + 5 处边界打磨）**：
  - **压缩体存活缓冲区预算对齐（A225-01）**：`IngressBody.ExposedByteArrayOutputStream` 封顶扩容（不越过 `bound`/`maxSingleBodyBytes()` 倍增，并在 `write` 扩容前做参数边界与 64 位防溢出校验），`decompressStream()`（按 `Math.max(compressedLen, compressed.length)` 计入原始存活容量）与 `readChunked()` 写入前均按预计存活数组容量扩展预算，`read()` 在 UTF-8/ISO-8859-1 解码期间全程保持覆盖 `Math.min(MAX_BYTES, Math.max(finalAllocation, liveAllocation))`，仅在 `decodedBytes = null` 后缩减租约；
  - **输出上限跨相邻句兼容恢复（A225-02）**：`ContextLimitRetry.statedOutputCap()` 在严格同子句匹配之后增加安全跨相邻句兜底（识别如 `"Invalid max_tokens parameter. The maximum allowed is 8192."` / `"参数 max_tokens 无效。不能超过 4096。"`），`OTHER_PARAM_MENTION` 同步扩展 `prompt`/`input_tokens`/`timeout`/`seed`/`batch_size`，继续严格拒绝串到其它参数的数值；
  - **Antigravity 恢复仅按身份/凭据字段校准（A225-06）**：`AccountRestStore.reconcileAntigravity()` 改用 `antigravityIdentityEquivalent()` 仅比对令牌/邮箱/项目/端点等身份与凭据字段（并移除已无调用的冗余 `jsonEquivalent`），恢复或导入同一账号仅改 `label`/`enabled`/`tier` 等展示元数据时不再误清 30 天 ToS 停用记录；
  - **WorkBuddy 11153 记忆延迟至 2xx 成功后写入（A225-07）**：`GatewayServer` 改用 `pendingWbAfterToolsLearn` 标记，仅在重试请求确认 `okStatus` 且非伪 200 错误信封后才写入 `AfterToolsMemory`，取消或重试失败不污染同账号后续请求；
  - **商业密钥池模型级容量限流收窄（A225-08）**：`CommercialKeyPool.classify()` 对明确限定到单模型的 `429`/`502`/`503` 容量报文（含 `"No available capacity for model ..."` 及带具体模型名的 `"Model <name> is currently at capacity"` 句式）归类为 `Scope.KEY_MODEL`，避免误伤同端点其它健康模型，同时保留无模型限定词与显式共享限流走 `Scope.PROVIDER`；
  - **面板状态口径与表单空值防误踩（A225-05 / A225-09 / A225-10）**：`dashboard.html` 的 `guardFormValues()` 将留空输入框恢复为字段默认值（读超时留空恢复 `180s`，显式输入 `15` 保留 `15s`）；`renderGuardStatus()` 明确区分「请求体裁剪」与「单请求入站上限（受并发预算约束）」；首页额度总览明确标示常规积分统计口径并对纯专属包账号单独提示（含陈旧快照标注）。
- **Root 与后台保活并发/信任边界与双档解耦（225）**：
  - `RootKeepAlive` 将原单一全局锁拆分为 `SU_LOCK`（`ReentrantLock.tryLock()` 快速拒绝并发 `su` 请求，避免连接池同步排队 35 秒）与 `DESIRED_LOCK`（配合单线程序号化 `DESIRED_EXECUTOR` 将 `syncDesiredState` 移出 Android 主线程消除 ANR）；
  - `PID_FILE` 迁入仅 root 可写目录 `/data/adb/allin-keepalive/root_watchdog.pid` 并收归 `0:0 0600`，`write_state` 与 `stopWatchdog` 增加 `[ ! -L ]` / `chown -h` 符号链接防护；
  - 引入独立 `root_gateway.desired` 解耦「档位 C 开机恢复白名单/拉起网关」与「档位 B 守护」，`applySystemWhitelist` 要求 `WHITELIST_OK > 0`，安装模块与启动守护改为 `.tmp` + `mv -f` + fail-fast 并校验 `/proc/$WP/cmdline`，拉活失败记 `revive_failed` 不误增 `reviveCount`，删除带副作用的 `GET /api/keepalive/root?probe=1`（统一走 `POST`），`disableAll` 真实合并 `removeBootModule` 返回值；
  - `RootKeepAlive.writeFlagFileLocked` / `markWatchdogStoppedState` 与 `AccountRestStore` 统一改用 `AtomicConfigFile.replace` 原子替换（移除非原子覆写回退），`antigravity/clear-disabled` 落盘失败回滚内存并返回 `500 persisted:false`；
  - `KeepAliveScheduler` 新增对称的 `shouldDowngradePendingMode()`，Android 12+ 撤销精确闹钟权限后重新排程可立即降级刷新元数据。
- **供应商协议、计费与隔离精准收口（225）**：
  - **Loomy 出图**：补齐 `target.account = account`，恢复 `X-Loomy-Device-ID` 与账号级限流身份对齐；
  - **WorkBuddy**：`UpstreamCatalog.applyWorkBuddyPricing` 与 `ModelBillingMetadata.normalize` 打通 `workbuddyPromotion` 透传契约，解决促销价与夜间防误标免费在 `normalizeCatalog` / `/api/providers/billing` 中被覆盖失效的问题；`11153` 记忆延迟至 `ContextGuard.fit` 校验通过后写入；`11159` 剥离改为 `canonicalJson` 值比对，同 `tool_call` ID 绝不误删客户端自带签名；图片超限报错同步更新为 `20 MiB`；
  - **ZCode**：非 `2xx` 且不含 `usage` 的 `1005`/`1113` 同步入库 `(stableAccount, model)` 60 秒冷却并规范返回 `429`，冷却键统一按 `stableAccount` 跨 JWT 轮换持久生效，`while (true)` 重试循环顶部补查本地冷却；面板领取请求及后端 `/api/zcode/gift` 的 `claim`/`claimall` 动作强制要求 `POST`（禁止 `GET` 及 WebView 自动重放）；
  - **CatPaw & 小浣熊 & MiniMax & 通用兼容**：`CatPawAuth.parseTurn` 改按 `toolCallId` 跨帧 upsert 对齐 `CatPawStream` 与上游；小浣熊 `401` 续期重放前清空 `raccoonError = null` 修复复用旧 `401` 错误体与漏检 `200109` 冷却；`forwardMiniMax` 仅在 `requestStreamOpened == true` 时置 `executionUnknown` / `stopFallback` 并在 `stopFallback` 返回前幂等结算 `minimaxLifecycle().finish`；`ContextLimitRetry` / `SamplingParamCompat` 切为无副作用 `plan*` 后仅在 `2xx` 成功且非伪 200 错误信封后才提交长期记忆，收紧 `statedOutputCap` 同子句绑定并给 `OutputCapMemory` 增加凭据维度隔离；
  - **CommercialKeyPool & AccountRoutingPolicy & AntigravityAuth & CustomProvider**：拆分显式组织/共享限流词优先于通用 `modelQuota`（保留模型容量 429 走 `KEY_MODEL`）；`AccountRoutingPolicy` 在无长窗压力回退全池时过滤已知 `5h` 归零账号；`AntigravityAuth.cloak` 对 `billing-header` 整行删除将游标推至行尾恢复严格 `O(n)`；清理 `forwardChat` 对 `CustomProvider.apply` 的重复调用；`refreshValueRecordedAsSpent` 提前核验账号导出携带来的 `"spent"` 标记。
- **Antigravity 30 天本地停用态闭环与恢复校准（223–225）**：
  - 路由调度（`dispatchCandidates`）、`buildTarget`、`/api/test-model`（含单模型与路由组探测）、`/api/auth/antigravity/sync-models` 与 `/api/antigravity/diag` 全面跳过 403 ToS 停用账号（全停用直返本地 `403 antigravity_account_disabled`）；`forwardAntigravity` 入口加非 `localRejection` 停用复查并携带单调 `agReqEpoch` 防止在途请求迟到 `403` 覆盖已解除/重登状态；整机备份恢复提交成功后同步按前后配置校准 `account_rests.json`；
  - `dashboard.html` 接入 `/api/account-ops/antigravity/disabled-status`（含 12s 节流轮询与切页强制刷新）与 `clear-disabled`（落盘失败保留 UI 状态），卡片与账号管理弹窗双端展示与解除。
- **Qoder 专属资源包与 Trae 过期包（223–225）**：
  - `ProviderAllowance.fromQoder` 支持仅有 `dedicatedResourcePackages` 无常规池的场景（且不伪造常规 `remaining: 0`），统一 `isSafeQoderWindowChar` 白名单净化标题并过滤已过期专属包；前端 `qoderDedicatedCreditsTotal` / `homeQuotaValueNode()` / `cardAccountAllowanceText()` 过滤已过期专属窗、按时间戳在 `providerBillingCache` 与 `homeQuotaCache` 间择优并支持纯专属包展示；
  - `fetchTraeAllowance` 先调用 `TraeAuth.expiry(...)` 正确跳过 `JSONObject.NULL` 与已过期包（阻止过期正余额或 `-1` 污染余额与 `unlimited`）。
- **请求体上限收敛、入站防线与流式账本（223–225）**：
  - `AllInClientHandler` 增设 RFC 9112 §9.6 有界早退半关闭与排空 `lingerClose()`（`shutdownOutput()` + 100 ms / 1 MiB 限额），防止 413/503 早退即刻关闭触发 TCP RST 截断响应体；
  - `GatewayServer` 在 `stopFallback` 收口 `MiniMaxLifecycle` 时对 `last.redirected` 传 `0L` 冷却（仅关闭租约、不误罚冷却）；
  - 修复 `bodyLimitBytes()` 错读 `"contextGuard"` 改为 `"guard"`，`ContextGuard.parseSaturatedLong` 解决私有 `JSONObject.optLong` 64 位截断回绕与 `BigDecimal` 大指数问题，`AllInRawHeaderInputStream` 严格返回 `417` 拒收重复/未知 `Expect`，双层收紧 `chunked` 大小行与 `trailer` 校验；
  - `IngressBody` 引入零多余拷贝 `ExposedByteArrayOutputStream`、解压期叠加 `wireLen` 计费（超预算优先 `413`）+ `Lease.shrinkTo` 及时归还与 `zstd` 4 路并发信号量；`ResponsesBridge` 改 `StringBuilder` 消 `O(n²)`；`CooldownFeedback` 加数学等价预检（不误伤 `\u4e2d` 中文转义）；`BoundedSseReader.MAX_EVENT_CHARS` 在低堆（128 MiB）按预算 75%（`6 MiB`）动态收敛；`dashboard.html` 全部 5 处默认读超时与 `180s` 对齐；`UsageLedger.Row` 新增 `customAnthropicRawIn` 支持后续分片仅改写或归零 `cache_read_input_tokens` 时幂等重算并恢复 `"known"`。

### 1. 发版前对抗式总审收口：8 项 P0 + 13 项 P1 全量修复与 `NewApi` 防线（222）
- **`minSdk 24` 红线永久锁死（P0-1 + `fatal 'NewApi'`）**：
  - `RootKeepAlive.execProcess` 移除 API 26 独占的 `Process.waitFor(timeout, TimeUnit)` / `destroyForcibly()`，改为 API 24–34 通用的独立守护线程等待 + `join(timeoutMs)` + `proc.destroy()` 与完整关流；
  - `MiniMaxAuth` 移除 API 31 独占的 `BigInteger.longValueExact()`，改为 API 1 兼容的 `bitLength() > 63` 判断；
  - `app/build.gradle` 开启 `lint { fatal 'NewApi' }`，从编译期永久封堵高版本 API 误用。
- **后台保活与面板关键修复（P0-2、P0-3、P1-10、P1-11）**：
  - `MainActivity.openPermissionSettings` 白名单补齐 `"exact_alarm"`，修复保活页点击精确闹钟去授权无响应；
  - `KeepAliveScheduler.request()` 改为 `SDK_INT >= 23 && canScheduleExactAlarms(c)` 调用 `setExactAndAllowWhileIdle`（失败平滑回落 `setAndAllowWhileIdle`），彻底解决 Android 7–11 闹钟被反复重置饿死；
  - `RootKeepAlive` 守护脚本迁入仅 root 可写的 `/data/adb/allin-keepalive/root_keepalive_watchdog.sh`（`0:0 0700`），网关关闭时禁止启动守护并校验存活 `WPID`，补 `nohup` 回退、`writeDesiredFile` 同步清 `.tmp`、`stopWatchdog` 等待退出并清 `.tmp.*`，`now_ms()` 与开机模块 `service.sh` 兼容 API 24–25；
  - `dashboard.html` 消除重复 `id="root-keepalive-card"` 改按 `.rk-card` 统一管理禁用态，守护已开启但无心跳时按钮切换为「重启守护」（`watchdog_start`）。
- **入站安全、并发与 ANR 防护（P0-4、P1-1、P1-2、P1-3）**：
  - `IngressBody` 为 `ZstdInputStream` 显式设置 `setLongMax(23)`（8 MiB RFC 8878 窗口上限，彻底封堵 ~100 B 恶意 `windowLog=27` 帧瞬申请 128 MiB 原生 C 堆触发 LMK 杀进程），解压后及时释放 `wireBytes` 并改用抗回绕 `nanoTime() - deadline >= 0L`；
  - `AllInRawHeaderInputStream` / `AllInClientHandler` 对畸形 chunked 强制置 `closed=true` / `mustCloseConnection()` 断链、封装 `currentBodyView()` 防止读穿 pipelined 下一请求、非法 `%` URL 编码返回 `400`、`sendStarted` 防重复写响应头；
  - `BoundedSseReader` 为并发 `reserve()`/`release()`/`close()` 增设私有锁，杜绝取消与读线程竞态导致全局 `ACTIVE` 预算变负或泄漏；
  - `GatewayServer.workBuddyChatSignatures` 改 `volatile` 双检锁，`onTrimMemory` 主线程无锁执行消除 ANR 风险。
- **路由、兼容缓存、账本与账号隔离（P0-8、P1-4、P1-5、P1-6、P1-12）**：
  - `GatewayServer.absorbUsage` 在 `hasInput==true` 覆写 `r.in` 时重置 `customAnthropicCacheAdjusted`，放宽扣减触发条件，修复自定义中转站 Anthropic SSE 在 `message_delta` 阶段防重计回弹及 `cache_read` 拆包漏扣；
  - `CustomMessagesCacheAccounting` 迁为 `GatewayServer` 实例级懒加载并将 `baseUrl` 短哈希纳入缓存键；`OutputCapMemory` 记忆上游原始 `stated` 上限；配置提交 `runPostCommitEffects()` 与高压 `onTrimMemory(level >= 40)` 自动清理三类易失兼容缓存；
  - `AccountRoutingPolicy` 在 5h 短窗已归零（`<= 0`）时返回 `-1` 避免反超未知/健康号，更新最优窗口时同步重置 `longTotal`；
  - `AccountRestStore` 异常清理 `.tmp` 且不先删原文件、`GatewayServer` 侧改 `volatile` 去选路全局锁竞争，删除或导入覆盖同 ID Antigravity 账号时同步清理停用状态；
  - `GatewayServer.isSafeQoderWindowName` 放行常见中文全角标点 `（）、，·：` 与 `%#`，避免专属资源包窗口被静默过滤。
- **供应商协议与凭据脱敏收口（P0-5、P0-6、P0-7、P1-7、P1-8、P1-9）**：
  - **WorkBuddy**：`isSignatureRefusal` / `isAfterToolsRefusal` 改为传入完整 JSON `error.body`（修复 11159/11153 码正则恒失效）；`WorkBuddyRefusalPolicy.Session` 新增 `rebase(JSONObject)` 防止 `compat.next` 用旧快照覆写 11159/11153 修正；
  - **CatPaw**：`CatPawToolBridge.streamStep` 新增 `finalFlush` 终态冲刷，杜绝行首未闭合 `{` 或 ` ``` ` 导致流式尾部正文被静默吞噬；修复 `objectEnd` 4 MiB 边界 `\` 卡死与 `{` 分支尾部空行提前截断；
  - **Doubao Work**：`DoubaoWorkAuth.SECRET_KV_RE` 补全 `sessionid_ss`/`odin_tt`/`uid_tt`/`sso_uid_tt`、保留 JSON 引号结构完整脱敏并新增裸 JWT 规则，全路径 `mapUpstreamError` 与登录/同步异常统一传 `account` 脱敏；
  - **ZCode**：`openStream` 排队放行后复查 60s `(account, model)` 冷却，`giftErrorResponse` 区分 `local_cooldown` 明确提示（ZCode 礼包仍保持手动领取，严禁静默切付费 Coding Plan）。

### 2. 第三批 · 方案 B 手机版实用均衡包（221）
- **WorkBuddy / WorkBuddy AI（4 项瘦身修复）**：
  - `WorkBuddyChatPolicy.fitSchemaSyntax` 精确剔除上游不支持的 `^[^\uD800-\uDFFF]*$` 正则（保留正常正则与 `\0` 转义）；
  - `WorkBuddyRefusalPolicy` 新增 `isAfterToolsRefusal` / `replyAfterTools` / 有界 `AfterToolsMemory(64)`，仅在明确 HTTP 400/11153 后于 `[..., tool, user+]` 间插空 `assistant` 重试 1 次；
  - `WorkBuddyChatSignatures` 追踪网关注入的 key，遭遇明确 400/11159 签名拒收时驱逐脏项并仅剥离网关注入的 `extra_fields` 重试 1 次（不动客户端自带签名）；
  - `UpstreamCatalog.workbuddy` 升级两遍公共前缀分组消歧（`-sg` 排前不丑化主模型），补齐 `modelPromotions` 促销展示（分时段不标全天免费）与 `workbuddy-ai` `^glm-` `supportsImages=false` 元数据。
- **ZCode**：识别非 SSE `<=64 KiB` HTTP 200 JSON 内嵌 `1005`/`1113` 转 429 并按 `(account, model)` 哈希冷却 60s（绝不静默切付费 Coding Plan）；全局并发上限由 `8` 降至 `6`。
- **Trae CN**：`TraeAuth.ugHeaders` 去掉无关聊天头仅发官方成长页必需头防 9074；`fetchTraeAllowance` 过滤已过期与已用尽包精准计算 `soonest`/`runsOutAt`/`runsOut`。
- **Qoder CN**：406 透传标准 `status=400, type:"content_filter", code:406` 不自动换号；`ProviderAllowance.fromQoder` 支持 `dedicatedResourcePackages` 专属资源包展示；`QoderCheckin.campaignStatus` 活动交接重叠时优先唯一 `CLAIMABLE`。

### 3. 大上下文入站、请求头、流式缓冲与供应商上限系统性放宽（219–220）
- **入站 HTTP 帧层与传输编码升级**：新增 `fi.iki.elonen.AllInClientHandler` 对接带 8 KiB 读缓冲的 `AllInRawHeaderInputStream`，绕过 NanoHTTPD 写死的 8 KiB `BUFSIZE` 将入站总请求头上限提至 **64 KiB**（超限标准返回 `431`），读头截止 **30s**、读体截止 **120s**，支持鉴权后 `Expect: 100-continue`、keep-alive 边界推进、有界 `Transfer-Encoding: chunked` 解帧与流式 `Content-Encoding: gzip` / `zstd` 解压。
- **`android:largeHeap="true"` 与动态预算**：`IngressBody.DEFAULT_LIMIT` 为 **32 MiB**（配置上限常数 `MAX_LIMIT = 128 MiB`，经 `IngressMemoryBudget` 动态上限 `clamp(32 MiB, 128 MiB, maxMemory * 35%)` 与 `3×` 放大系数收敛后，单请求实际有效入站上限约 **10.6–42.66 MiB**，8 并发槽、增量 `Lease.expandTo`/`shrinkTo`，解压期叠加输入计费，`zstd` 上限 4 路并发）；`BoundedSseReader` 单行 **4 MiB** / 单事件 **6–8 MiB**（低堆按预算 75% 动态收敛）/ 全局并发 **32–128 MiB**；`WorkBuddyChatSignatures` 升级动态堆预算（**4M–16M** 字符 [约 **8–32 MiB** UTF-16] / **2M** 字符单轮 / **512** 轮 / **2 小时** TTL）并接通 `onTrimMemory`。
- **全线供应商与桥接器上限拉齐**：`Responses` / `AnthropicBridge` / `WorkBuddy` / `CooldownFeedback` / `ZCodeToolSearchPolicy` / `NativeAnthropicStream` 统一拉齐 **8 MiB**；`DeepSeekToolBridge` **2 MiB**、`CatPawToolBridge` **4 MiB**、`Trae`/`Qoder`/`DoubaoWork` 流 **4–16 MiB**；`Antigravity`/`Codex` 响应头 **32 KiB / 128 KiB**、`anthropic-beta` **8192**、`BoundedResponse` **16 MiB**（`Loomy` 生图 **24 MiB**）、`ContextGuard` 默认读超时 **180s**（生图 **300s**）。

### 4. 上游 `magpie` / `npm-plugins` 第一、二批移动端适配（218）
- **第一批（安全与 5 家供应商）**：Doubao Work 上游错误回显脱敏；Trae CN 补齐 `builder_v3`/`builder` 7 通道；Loomy 2.0.0 确定性 `deviceId`（零硬件码/明文隐私）与 6 链路头；Antigravity 0.2.6 O(n) 语义改写引擎与空 part 过滤；ZCode 4.1.2 `<system-reminder>` 结构与稳定 `X-Device-Mid`；CatPaw 0.2.8 正文+独立行工具混排与原生 `tool_use` 支持。
- **第二批（容错、路由与隔离）**：`CommercialKeyPool` 模型缺失与 agy 模型级 429 精准冷模型（修复 `safeRejection` 硬编码 `Scope.KEY`）；同协议直透保留校验后的客户端 `Accept`；`SamplingParamCompat` `temperature`/`top_p` 拒收自动剥离单次重试；`ContextLimitRetry` 强语境单次输出上限记忆；`CustomMessagesCacheAccounting` 自定义中转站账本防缓存重计；`AccountRoutingPolicy` `pace` 纳入 5h 短窗轻封顶；`AccountRestStore` 独立原子落盘 Google 403 ToS 停用状态（上限 30 天，不改 `config.json` 与导出，支持面板解除与重登自清）。

### 5. 后台保活增强：非 Root 短板修补 + Root 三档完全保活（215–217）
- **非 Root 保活**：补齐 Android 12+ `SCHEDULE_EXACT_ALARM` 权限与直跳、新增 15 分钟持久化 `KeepAliveJobService` 双轨兜底、划卡 2.5s 防抖快速自检、退后台清理 WebView RAM 缓存；`BootReceiver` 监听精确闹钟权限与系统时钟/时区变更自动重排并升级闹钟；`KeepAliveReceiver` 同步持有 15s 有界 `PARTIAL_WAKE_LOCK` 消除息屏竞态窗；ColorOS 省电详情页参数直达。
- **Root 三档完全保活（可选 · 默认关闭，兼容 Magisk / KernelSU / APatch）**：
  - 档位 A（零驻留白名单）：一键下发 Doze 白名单、AppOps 全套放行与 `active` Standby Bucket；
  - 档位 B（独立防冻防杀守护）：逃逸 App cgroup，同时对抗 cgroup v2 `cgroup.freeze`、cgroup v1 freezer 与 `SIGSTOP`，被杀带 15s 冷却拉活，严格遵守手动停服标记，零内核 WakeLock；
  - 档位 C（透明开机自启模块）：一键部署/卸载 `/data/adb/modules/allin-keepalive/`；
  - 绝对安全边界：主网关与 WebView 始终运行于非特权 UID，`/api/keepalive/root` 仅限本机回环 + 管理凭据 + 硬编码动作白名单。

---

## 二、测试与验证口径（实测与未测严格区分）

- **最新交付版 `1.3.1-test`（构建 `263`）回归验证与 `emulator-5580` 实机验收（2026-12-09 全部实跑通过）**：
  - **面板全套回归**（`node scripts/run-dashboard-regressions.cjs`）：**79/79 通过**（`0 failed`，含 Build 263 扩充后的 `tests/dashboard-custom-selection.cjs`〔旧勾选/未勾选下线模型彻底清除、多轮重拉、失败/过期草稿保护与 360/390 窄屏不溢出〕、`tests/dashboard-group-custom-name.cjs`〔改名弹窗、删除彻底移除与模型面联动刷新〕、`tests/dashboard-bugfix-255.cjs`〔4 项实测 Bug 回归〕与逐字符 API 24 词法守卫 `tests/dashboard-api24-webview-compat.cjs`）。
  - **Java 专项回归、Fatal Lint 与原签校验**：
    - Build 263 自定义目录套件：`StandardModelCatalogHttpTest`（含 `cache-control: no-cache` 校验）、`CustomModelSelectionHttpTest`（53 断言）、`CustomProviderHttpTest`（270 断言）**3/3 PASS**；
    - Build 261–262 Qoder 与目录门禁套件：**18/18 PASS**（0 失败），Build 256 `:app:recentUsageRoutingHttpTests`（含 `customGroupNameSyncAndExposure()`）PASS；
    - `:app:lintVitalRelease`（API 24 `fatal 'NewApi'` **0 错误**）+ `:app:assembleRelease` 全绿，`apksigner verify --min-sdk-version 24` 原证书 `CN=Gaeul`（SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`，v2+v3），`versionCode=263` / `versionName=1.3.1-test` / `minSdk=24` / `targetSdk=34`。
  - **Android 14（API 34，`emulator-5580`，`AllIn_UserTest_API34`）覆盖升级与实机验证（Builds `255 → 263`）**：
    - Build 263 原签覆装冷启 `/api/health` 200，`LOGCAT_JS_ERR=0, FATAL=0`；对接返回 `Cache-Control: max-age=3600` 的合成上游连续两轮实调 `/api/providers/custom/catalog`，均实打上游且携带 `Cache-Control: no-cache` / `Pragma: no-cache`，第二轮干净返回最新目录 `["keep-alive-1","brand-new-2"]`，在线 `dashboard.html` 已核验生效最新清理逻辑；
    - Build 261–262 Qoder CN 真号实机验收：设备流登录、`/api/auth/qoder_cn/sync-models`（15 模型 `SYNC_OK=True`）、`/v1/models`、`usage`、`queue/status` 与 `ask/finish` 全通；实机 + 官方 Qoder CN 桌面端同号对照证实当前 `p4 / 10605 / RESOURCE_LIMIT` 属 Qoder CN 服务端侧限流排队（对应上游 `magpie-community/plugins#2186`），Build 262 实测 **387 ms** 快速收敛释放租约并返回 `503`；
    - Build 255–260 实机验收：关闭路由组开关锁定、`animator_duration_scale=0` 点绿盾正常渲染、高级设置强杀冷启完整保留无 `IOException`、中文路由组自定义改名与删除后 `/v1/models` 即时同步全部通过。
- **阶段里程碑 `1.3.1-test`（构建 `254`）Android 7.0（API 24）+ Android 14（API 34）双系统全链路验收（2026-12-09 历史基线）**：
  - 前端面板回归（`node scripts/run-dashboard-regressions.cjs`）：**77/77 通过**（`0 failed`，含新增逐字符词法守卫 `tests/dashboard-api24-webview-compat.cjs`）。
  - Java 构建、`NewApi` Fatal Lint 与原签校验（继承 Build 253 零 Java 代码变更的全量回归基线 + Build 254 复跑 `:app:codexDiagnosticsAndRedactionHttpTest :app:compileDebugAndroidTestJavaWithJavac :app:lintVitalRelease :app:assembleRelease`）：**100% 通过**；`apksigner verify --min-sdk-version 24` 原证书 `CN=Gaeul`（SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`，v2+v3），`aapt2 dump badging` 确认 `com.gaeul.allin` / `versionCode=254` / `versionName=1.3.1-test` / `minSdkVersion='24'` / `targetSdkVersion='34'`。
  - **Android 7.0（API 24，`emulator-5582`，`AllIn_Api24Test`，`ro.build.version.sdk=24`，`x86_64`，`NVIDIA GeForce RTX 5070 Ti Laptop GPU`，Chrome 69 WebView）完整运行验收通过**：
    - **全新安装与冷启动**：`AllIn-release.apk`（Build 254）冷启 **415 ms** 返回 `:3425/api/health` 200，`GatewayService` `isForeground=true` / `foregroundId=3425`（API 24 `legacy` FGS 模式正常）；首次设置向导与主控制台实屏完整渲染，**`MagpieWeb` 0 条 JS 报错**；
    - **双向鉴权、跨站拦截、口令碰撞与父目录持久化**：`/api/setup`、碰撞口令 `POST /api/server-key` 400 拦截、`/api/config` 含 API 24 父目录 `Os.fsync` 落盘、`POST /api/setup/complete` 200、推理口令访问 `/api/*` 401、管理凭据访问 `/v1/*` 401、`GET /api/server-key` & `/api/eta/import` 200（`Cache-Control: no-store`）、跨站 `Origin: https://evil.example` 403 全部通过；
    - **三协议流式工具调用往返**：`/v1/chat/completions`（SSE 两轮工具往返 `t1Ms=10, t2Ms=8`）、`/v1/responses`（SSE 工具往返 `8ms`，校验输出 `logprobs: []`）、`/v1/messages`（含空签名思考块 + `tool_result`，`7ms`）全部通过；
    - **后台切回与 SAF 加密备份降级门禁**：`KEYCODE_HOME` 切后台 3s 后 `/api/health` 200、切回前台同 PID（`5409`）`/api/health` 200；在主控制台展开「本地加密备份与恢复」点击「导出加密备份」，实屏确认弹出原生 Toast **「加密备份需要 Android 8.0 或更高版本。」** 且零崩溃；
    - **旧版同签覆盖升级（Build `247 → 254`）**：`adb install -r` 原地升级至 `versionCode=254`，`gateway-management-credential`（SHA-256 哈希一致）、自定义推理口令、`setup.done=true`、自定义 `openai` 供应商与账号 100% 保留，双向鉴权隔离均为 401；全新安装与覆盖升级全量 `logcat` 均 **0 条 `com.gaeul.allin` `VerifyError`/`NoClassDefFoundError`/`NoSuchMethodError`/`FATAL EXCEPTION`/`ANR` 及 0 条 `MagpieWeb` JS 错误**。
  - **Android 14（API 34，`emulator-5580`，`AllIn_UserTest_API34`）覆盖升级冒烟通过（Build `253 → 254`）**：`versionCode=254`，强杀冷启 `/api/health` 200，`/v1/models` 200（109 模型），双向鉴权隔离均 401，`workbuddy/hy4flash-free` 真号在线推理 200，`MagpieWeb` 0 JS 报错、0 崩溃（同设备 Build 253 已完成原签覆装、跨站拦截、受控低堆、SAF v2 加密备份往返及 28 分钟 Doze 观测通过）。
- **构建 `247` 全量自动化验证与 `emulator-5580` 全 28 家供应商实测（2026-12-08 历史基线）**：
  - 前端面板回归（`node scripts/run-dashboard-regressions.cjs`）：**76/76 通过**（`0 failed`）。
  - Gradle 全量回归 + `NewApi` Fatal Lint + 原签打包（`:app:offlineTests :app:streamingHttpTests :app:setupKeyHttpTests :app:nativeAnthropicHttpTests :app:compileDebugAndroidTestJavaWithJavac :app:lintVitalRelease :app:assembleRelease`）：**100% 通过**（全部 **314** 个 `:app:offlineTest_*` 离线测试类 + 全套环回 HTTP + androidTest 编译 + `lintVitalRelease` `fatal 'NewApi'` 0 错）；`apksigner verify` 原证书 `CN=Gaeul`（SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`），`aapt2 dump badging` 确认 `com.gaeul.allin` / `versionCode=247` / `versionName=1.3.1-test` / `minSdkVersion='24'` / `targetSdkVersion='34'`。
  - `emulator-5580` 全 28 家供应商多轮 Agent 工具调用矩阵：
    - **7 家有余量真号供应商**（`workbuddy/hy4flash-free`、`workbuddy-ai/hy4flash-free`、`trae-cn/Doubao-Seed-2.1-Turbo`、`raccoon/sn-sensenova-6-8-flash-lite`、`loomy/spark-x2.6`、`minimax-code/MiniMax-M3.1-Flash`、`doubao-work/seed-lite-7b`）：实机多轮工具往返（Turn 1 `tool_calls` → Turn 2 回传 `role: "tool"` 精准召回）+ SSE 流式工具调用（`[DONE]`）**7/7 全绿**；`catpaw` 真号余额不足精准返回 `402` 未重放；
    - **15 家 `baseUrl` 无真号/停用供应商**（`cline`、`github-copilot`、`openai`、`anthropic`、`deepseek`、`siliconflow`、`openrouter`、`tencent`、`agentmore`、`wenxin_web`、`meoo`、`runable`、`dangbei`、`tabbit`、`custom-*`）：在 `emulator-5580` 真 APK 进程内经 `adb reverse` 本地合成上游完成多轮工具往返与 SSE 流式工具调用 **15/15 全绿**；
    - **6 家域名锁定供应商**（`zcode`、`catpaw`、`qoder_cn`、`codex`、`deepseek_web`、`antigravity`）：经对应合成上游全链路环回 HTTP 套件（`ZCodeBoundaryGatewayHttpTest`、`CatPawIncrementalHttpTest` 352 checks、`QoderAgentBoundaryHttpTest`、`CodexChatProjectionHttpTest`、`DeepSeekHarnessGatewayHttpTest`、`AntigravityCompatibilityGatewayTest` 53 checks）**6/6 全绿**；
    - **三大客户端协议工具往返实机复核（Build 247）**：`workbuddy/hy4flash-free` 在 `/v1/chat/completions`、`/v1/messages`（修复无签名思考块后 Turn 1→Turn 2 200 精准召回 `ANTH_5580_OK`）及 `/v1/responses`（Turn 1→Turn 2 200 精准召回 `RESP_5580_OK`）全部通过，`CRASHES=0`。
- **构建 `246` 历史验收记录**：
  - 前端面板回归（`node scripts/run-dashboard-regressions.cjs`）：**76/76 通过**（`0 failed`）。
  - Gradle 全量回归 + `NewApi` Fatal Lint + 原签打包（`:app:offlineTests :app:streamingHttpTests :app:setupKeyHttpTests :app:nativeAnthropicHttpTests :app:compileDebugAndroidTestJavaWithJavac :app:lintVitalRelease :app:assembleRelease`）：**745 项任务 100% 通过**（全部 **314** 个 `:app:offlineTest_*` 离线测试类，含 `GatewayFenceInterleavingOfflineTest`、`RaccoonCommitInFlightOfflineTest`、`PlanBSharedRefreshOfflineTest`、`ZCodeBoundaryGatewayHttpTest` 新增 Build 246 专项回归）；`lintVitalRelease`（`fatal 'NewApi'`）**0 错误**；`apksigner verify` 原证书 `CN=Gaeul`（SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`），`aapt2 dump badging` 确认 `com.gaeul.allin` / `versionCode=246` / `versionName=1.3.1-test` / `minSdkVersion='24'` / `targetSdkVersion='34'`。
  - 低堆内存专项验证：`-Xmx128m` `LimitRelaxationAndStressOfflineTest`（**44 checks PASS**）、`-Xmx160m` `Audit53RegressionTest`（**77 checks, 0 failures**）均通过。
  - `emulator-5580` 实机保留数据覆装冒烟：`245 → 246` 覆装成功，强杀冷启 `/api/health` **~1.0s** 返回 `200`，`/v1/models` 返回 `200`（`191` 个模型），推理口令访问 `/api/config` 严格拦截返回 `401`，`workbuddy/auto` 真号非流式与 SSE 流式（含 `[DONE]`）均 `200`，`CRASHES=0`。
- **构建 `237` 自动化全量验证（历史完整基线）**：
  - 前端面板回归（`node scripts/run-dashboard-regressions.cjs`）：**76/76 通过**（`0 failed`）。
  - Gradle 全量回归 + `NewApi` Fatal Lint + 原签打包（`:app:offlineTests :app:streamingHttpTests :app:setupKeyHttpTests :app:nativeAnthropicHttpTests :app:lintVitalRelease :app:assembleRelease`）：**710 项任务 100% 通过**（**309** 个 `:app:offlineTest_*` 离线测试类，含 `Audit214To221FixOfflineTest` **297 checks**〔新增 Build `237` 全部 P0/P1/P2 专项断言〕、`NetworkPolicyOfflineTest` **OK**、`RootKeepAliveOfflineTest` **67 checks**、`ZCodePatAndVersionOfflineTest` **81 checks**、`GatewayModelsNonBlockingHttpTest` **28 checks**、`WorkBuddyMultiAccountRegressionTest` **114 checks**、`AccountManagementRegressionTest` **666 checks**）；`lintVitalRelease`（`fatal 'NewApi'`）**0 错误**；原签 APK 输出为 `app/build/outputs/apk/release/AllIn-release.apk`（`6,587,111` 字节）。
  - 低堆内存专项验证：`-Xmx160m` `Audit53RegressionTest`（**77 checks, 0 failures**）、`-Xmx128m` `LimitRelaxationAndStressOfflineTest`（**44 checks**）均通过。
  - 原签与清单校验（`apksigner verify` + `aapt2 dump badging`）：证书 `CN=Gaeul`（SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`），`com.gaeul.allin` / `versionCode=237` / `versionName=1.3.0-test` / `minSdkVersion='24'` / `targetSdkVersion='34'`。
- **构建 `237` 模拟器严格端到端实测状态（2026-12-07 23:25 UTC+8 实测通过）**：
  - 在 `emulator-5580`（`AllIn_UserTest_API34`，独显渲染器确认 `NVIDIA GeForce RTX 5070 Ti Laptop GPU`）完成 `236 → 237` 原签保留数据覆盖安装（`versionCode=237 / minSdk=24 / targetSdk=34`），13 家启用供应商与账号 100% 保留，`:3425/api/health` 返回 `HTTP 200 (ok:true)`、`/v1/models` 返回 `195` 个模型；
  - 帧层与安全攻击实机拦截：重复 `Host` 头返回 `HTTP/1.1 400`、`HTTP/1.0 + Transfer-Encoding: chunked` 返回 `HTTP/1.1 400`、68 KiB 大请求头返回 `HTTP/1.1 431`、恶意 `zstd windowLog=27` 炸弹返回 `HTTP 400`；管理接口 `/api/guard`（`ingressMaxBodyBytes=33554432`）、`/api/keepalive/root`、`POST /api/account-ops/antigravity/disabled-status`、`GET /api/zcode/gift?action=claimall`（`405 POST required`）及 `qoder_cn`/`trae-cn`/`workbuddy` 计费接口均 `200`；
  - 协议兼容与多供应商真号实测：`workbuddy/auto`（`gzip` + `max_tokens=4294967297` 200、`max_tokens=null` SSE 200 `[DONE]`、`/v1/responses` 流式 `response.created`→`response.completed` 200、`/v1/messages` 2.3 KiB `anthropic-beta` 200、36 KB 长工具往返 + 剔除禁用正则精准召回 `MARKER_237_END` 200），以及 `workbuddy-ai/auto`、`trae-cn/Doubao-Seed-2.1-Turbo`、`raccoon/raccoon-090dd3`、`doubao-work/auto`、`loomy/spark-x2.6` 共 **6 家真实供应商全部直出 200**；
  - 并发、保活、冷启与 ETA 端到端实测：12 线程 24 路混合并发压测 **24/24 PASS**；通知栏「自检 / 恢复」与 `KeepAliveJobService (#34251)` 均生效；`am force-stop` 强杀后冷启 **703 ms** 恢复 200；ETA（`io.github.mangi.eta`，`workbuddy/deepseek-v4.1-flash`，`Low` 思考档）端到端流式对话实测 `1.2秒 · 120 tok/s` 返回 `ETA 237PASS`；全程 `FINAL_CRASHES_237=0`，`TOTAL PSS: 100,283 KB`（Native 35.1 MB / Dalvik 11.0 MB）。
- **构建 `236` 历史基线实测记录**：
  - 前端面板回归（`node scripts/run-dashboard-regressions.cjs`）：**76/76 通过**（`0 failed`）。
  - Gradle 全量回归 + `NewApi` Fatal Lint + 原签打包（`:app:offlineTests :app:streamingHttpTests :app:setupKeyHttpTests :app:nativeAnthropicHttpTests :app:lintVitalRelease :app:assembleRelease`）：**710 项任务 100% 通过**（**309** 个 `:app:offlineTest_*` 离线测试类，含 `Audit214To221FixOfflineTest` **271 checks**〔新增 Build `236` 全部 P0/P1/P2 专项断言〕、`ZCodePatAndVersionOfflineTest` **81 checks**、`GatewayModelsNonBlockingHttpTest` **28 checks**、`GatewayAccessCatalogOfflineTest` **PASS**、`AccountExportSelectionOfflineTest` **67 checks**、`WorkBuddyMultiAccountRegressionTest` **114 checks**、`AccountManagementRegressionTest` **666 checks**）；`lintVitalRelease`（`fatal 'NewApi'`）**0 错误**；原签 APK 输出为 `app/build/outputs/apk/release/AllIn-release.apk`（`6,586,915` 字节）。
  - 低堆内存专项验证：`-Xmx160m` `Audit53RegressionTest`（**77 checks, 0 failures**）、`-Xmx128m` `LimitRelaxationAndStressOfflineTest`（**44 checks**）均通过。
  - 原签与清单校验（`apksigner verify` + `aapt2 dump badging`）：证书 `CN=Gaeul`（SHA-256 `34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443`），`com.gaeul.allin` / `versionCode=236` / `versionName=1.3.0-test` / `minSdkVersion='24'` / `targetSdkVersion='34'`。
- **构建 `236` 模拟器实测状态（2026-12-07 22:00 UTC+8 实测通过）**：
  - 在 `emulator-5580`（`AllIn_UserTest_API34`，独显渲染器确认 `NVIDIA GeForce RTX 5070 Ti Laptop GPU`）完成 `235 → 236` 原签保留数据覆盖安装（`versionCode=236 / minSdk=24 / targetSdk=34`），`:3425/api/health` 返回 `HTTP 200 (ok:true)`、`/v1/models` 返回 `195` 个模型；
  - 真号实测 `workbuddy/auto` 非流式 `gzip` 返回 `HTTP 200 [OK_236]`、SSE 流式返回 `HTTP 200 (hasDone=True)`；实机连续 2 次点按「导出账号」均经 SAF 写出 `1,362 B` 合法 JSON（随后已清理）；全程 `CRASHES_236=0`，`TOTAL PSS: 115,224 KB`（紧前基线 Build `235` 同日同设备已完成多供应商 6 家 200、WorkBuddy 35.7 KB 长工具往返、治理页 CSV 导出、导入→导出跨流、冷启 571ms、8 路并发及 ETA `Low` 思考档端到端全通）。
- **构建 `222–224` 专题专项验证记录（历史基线）**：
  - 构建 `224` Android 原生 `libzstd-jni.so` 实测（恶意 `windowLog=27` 返回 `HTTP 400` 且原生堆零飙升，合法 `zstd` 帧 `workbuddy/auto` `HTTP 200`）与构建 `222–224` 多供应商（`workbuddy-ai/auto`、`trae-cn/Doubao-Seed-2.1-Turbo`、`qoder_cn`）及非法 `%ZZ` 返回 `HTTP 400` 已于对应轮次实测通过。
- **历史阶段真机验收基线（构建 215–221）**：
  - 构建 `220` 在 Android 14 模拟器完成 36 KiB/68 KiB 头、118 KiB `chunked+gzip`、`zstd`、45.7 KiB 长工具往返、2.5 KiB `anthropic-beta` 与 48 并发 TCP 混合压测全绿；
  - 构建 `221` 在 Android 14 模拟器完成 WorkBuddy（WB-1/WB-3）、WorkBuddy AI（WB-4）、Trae CN（TR-1/TR-2）、Qoder CN（QD-2）四大供应商真号实测全绿；
  - 构建 `215–217` 在独立 Magisk 28.1 模拟器完成 Root 三档授权、强制停止 7 秒拉活、冷重启 9 秒开机自启、cgroup v2/`SIGSTOP` 5 秒解冻与一键停止卸载闭环实测。
- **未执行 / 待后续复核项**：
  - 低 RAM OEM 实体机、Android 7.0/7.1（API 24–25）实体机、Root / Magisk 冷启动及 KernelSU / APatch 实体管理器、OEM 双机迁移实测（本轮已补齐 Android 12+ 备份与双机迁移排除规则声明，待真机硬件反馈）；
  - GitHub 提交、推送、Tag 与正式 Release 尚未执行（最终版本号已确认为 `1.3.1-test`，待用户明确授权后执行发版操作）。
