# Build 296 + WPS Comate 模型清单管理 · 本地验证记录

日期：2026-12-25。分支 `rusalka`，合并提交 `44b0855`（`Merge xunianooo/All-in main (Build 296) into rusalka（本地整合）`，第二父提交 `9da4886`）。
改动先在本地工作树完成回归，后按老大明确授权提交并 push 到 `origin/feature/wps-comate-reverse-proxy`（`github.com/qaz617/All-in`，快进、未 force）；未动 `main`、未触发 CI。

## 改动摘要
- 本地合并上游 6 个提交（Build 286/291/293/296、CODEOWNERS、CONTRIBUTING），`git merge --no-ff` 无冲突；保留 coexistence 后缀与 `offlineTestMains` 中的 Comate 测试登记。
- 修复「Comate 模型名添加后无法修改/删除」：
  - 新增 `POST /api/auth/comate/models`（`action=list/add/rename/delete/replace`），写入在 `synchronized(this)` 内基于当前 `configJson` 定点修改并 `saveConfig(staged)`；`rename` 重名 409、未命中 404、ID 非法 400，`replace` 空数组即清空。
  - `syncComateModels()` 改为显式给 `models`/`text` 时整表替换（空即清空），未给清单时仍是查询。
  - 面板把 Comate 卡「查看模型清单」换成「管理模型清单」，`renderAllModelsTags()` 对 comate 走 `renderComateModelEditor()`：每条 `<input>` + 保存/删除，末尾「清空清单」；失败保留输入并提示。
  - 新增 `tests/dashboard-comate-model-editor.cjs` 并登记到 `scripts/run-dashboard-regressions.cjs`；`ComateGatewayHttpTest.modelEditing()` 覆盖 list/add/rename/冲突/未命中/非法 ID/delete/replace/clear/sync-models；`docs/WPS_COMATE_REVERSE_PROXY.md` 接口表与使用步骤同步。

## 实跑命令与结果
| 命令 | 结果 |
|---|---|
| `./gradlew :app:compileReleaseJavaWithJavac --no-daemon` | BUILD SUCCESSFUL in 53s（7 tasks） |
| `./gradlew :app:offlineTest_ComateGatewayHttpTest --no-daemon` | `ComateGatewayHttpTest OK`，BUILD SUCCESSFUL in 13s |
| `./gradlew offlineTests --continue --no-daemon` | **BUILD SUCCESSFUL in 9m56s，632 actionable tasks（624 executed, 8 up-to-date）**；含 `ComateGatewayHttpTest OK`、`ComateReverseProxyOfflineTest OK`、`GatewayReleaseHardeningOfflineTest OK` |
| `./gradlew streamingHttpTests setupKeyHttpTests --continue --no-daemon` | BUILD SUCCESSFUL in 3m7s（48 tasks, 40 executed） |
| `CHROME_BIN=... node tests/dashboard-comate-model-editor.cjs` | PASS（改名/删除/清空/失败保留输入与提示） |
| `CHROME_BIN=... node scripts/run-dashboard-regressions.cjs` | 83 套通过 79、失败 4；新增用例在批量中通过 |
| `./gradlew :app:assembleDebug --no-daemon` | BUILD SUCCESSFUL in 25s，产物 `app/build/outputs/apk/debug/AllIn-debug.apk`（7.3M） |

## 回归判定（基线对照）
基线取合并提交 `44b0855` 的独立 worktree（不含本次修复）：
- 批量失败的 4 套：`dashboard-provider-cards-buttons`（`precondition scroll too small: y=0`）、`dashboard-dock-lens`（无 WebGL）、`dashboard-interaction-motion`（80ms 计时）、`dashboard-routing-v3-strategies`（`lazy slider did not create a GL canvas`）。
- 基线同样红：`dashboard-dock-lens`、`dashboard-routing-v3-strategies`、`dashboard-provider-cards-buttons`；`dashboard-interaction-motion` 与其余三套在当前树单跑通过。按 skill 口径全部算环境/抖动，不是本次改动引入的回归。
- `offlineTests` 首次不带 `--continue` 时 `GatewayReleaseHardeningOfflineTest` 的 `Connection reset` 是回环抖动，基线单跑同样红；带 `--continue` 的完整套件中该用例 `OK`。

## 产物
- `app/build/outputs/apk/debug/AllIn-debug.apk`：`com.gaeul.allin`，`versionCode=296`，`versionName=1.3.4-test-hotfix`，minSdk 24 / targetSdk 34；SHA-256 `bf1777f56c1ce56787537cd4f3c9b0fbc1d08cc25a0b0febdbb230bbb03feb77`。
- 签名：`C=US, O=Android, CN=Android Debug`，证书 SHA-256 与 `docs/RELEASE_SIGNING.md` 记录的正式指纹不一致；仅 debug 签名，**不是**可发布/可覆盖安装的原证书包。
- 共存包（后续按老大要求用 `com.gaeul.allin.comate` 包名重打）：`./gradlew :app:assembleDebug -PcoexistSuffix=comate --no-daemon` → BUILD SUCCESSFUL in 5s（34 tasks, 9 executed）；产物 `app/build/outputs/apk/debug/AllIn-comate-debug.apk`（7.3M），`com.gaeul.allin.comate` / versionCode 296 / `1.3.4-test-hotfix-comate`；SHA-256 `055698c2271b0845d15c58a48c849d0eb27251229727f35ad859fa82f652e31e`；同一 debug 证书。包内 `assets/dashboard.html` 与 `classes4.dex` 同样通过修复内容核验。注意 AGP 的输出目录按 `archivesName` 收敛，重打共存包会清掉同目录旧的 `AllIn-debug.apk`；要回正式包名再跑一次不带后缀的 `assembleDebug`。
- 两份包的内容核验方式一致且均通过：`assets/dashboard.html` 含 `postComateModelAction` / `renderComateModelEditor` /「管理模型清单」，`classes4.dex` 内含 `/api/auth/comate/models` 与 `manageComateModels`，确认本次修复已打进包。

## 未完成 / 阻塞（需老大协助）
1. 本机没有正式签名材料：`~/.config/alma/memory/projects/all-in-signing.md`、私密签名目录、`build-signed.py`、`START-HERE.md` 均不存在；`docs/RELEASE_SIGNING.md` 指向的持久项目记忆缺失，也没有 PROJECT_MEMORY.md 可查。按规则不得重新生成密钥替代原证书 → 无法用原证书签名打包。
2. 本机没有 Android Emulator / AVD：`adb devices` 为空，`avdmanager list avd` 为空，SDK 无 `emulator` 目录，`~/.android/avd` 为空 → `emulator-5580`（`AllIn_UserTest_API34`）无法启动或核对序列号。
3. 因此第 5 项「原证书签名打包 + 在 emulator-5580 覆盖安装并复测受影响场景」未执行；设备复测按 AGENTS.md 口径**不算交付完成**。未做 `adb install`、未清数据、未动 `emulator-5554`、未创建 `adb forward`。

需要老大提供：私密签名目录位置（或在本机补回 `all-in-signing.md`），以及 `AllIn_UserTest_API34` AVD 的启动环境/序列号；之后按 AGENTS.md 继续签名、核对 APK、覆盖安装并复测。

## 设备复测清单（待安装正式签名包后由老大点）
1. 打开面板 → WPS Comate 卡 → 点「管理模型清单」：清单按条显示 `<input>` + 保存/删除 + 清空清单。
2. 新增一条合成模型 ID（形如 `41000207/deepseek/deepseek-v4-flash//public`），改输入框内容 → 点「保存」：提示「模型 ID 已更新」，该行显示新 ID，摘要「共 N 个」不变。
3. 点某条「删除」→ 确认：该行消失、数量减一；再点「清空清单」→ 确认：显示「尚未添加模型」、数量归零。
4. 重进面板/刷新：改动持久存在；用 `POST /api/auth/comate/models {"action":"list"}` 复核服务端清单与面板一致。

## 清理
- 基线 worktree 用完即 `git worktree remove --force`（执行记录见本次会话）；未留后台 Gradle/浏览器进程、未留 adb forward。
