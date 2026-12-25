# All-in 协作者工作说明

本文档面向 xunianooo/All-in（Android 应用，包名 com.gaeul.allin）的协作者及其 Agent。仓库所有者是 xunianooo（Gaeul）。请严格按以下规则工作。

## 协作者的权利

- 可以：向仓库推送自己的分支、提交 Pull Request、提 Issue、评论和参与讨论、Review 他人的 PR；在 PR 获得批准后自行合并。
- 不可以：直接推送或强推 main 分支、删除 main、创建/移动/删除任何 tag、修改仓库设置、管理协作者、修改或删除已发布的 Release。
- main 分支受保护：所有改动必须经 PR 合并，必须获得所有者批准（CODEOWNERS 审核），新推送会使已有批准失效，PR 评论必须全部解决后才能合并。

## 提交代码的流程

1. 从最新 main 拉分支，分支名用 feat/、fix/、docs/、refactor/ 等前缀加简短英文描述，如 fix/trae-ua-header。
2. 只做与任务相关的改动，不要夹带无关重构；不要提交任何密钥、令牌、真实账号凭据或签名材料。
3. 修改 .github/workflows/、CODEOWNERS、签名与发版相关文件前，必须先在 Issue 中说明并取得所有者明确同意。
4. 提交前自测（JDK 17、Android SDK 37）：
   - ./gradlew offlineTests --no-daemon
   - 涉及面板改动时运行 node scripts/run-dashboard-regressions.cjs
   - ./gradlew assembleDebug --no-daemon 确认能构建
5. 开 PR 到 main，标题简明，说明必须包含：改动目的；新加了什么、改了什么、减少/删除了什么（文件与功能层面）；测试结果（实际跑了什么、结果如何，没跑的如实说明）；风险与未验证项；关联 Issue 编号。
6. 收到 Review 意见后在同一分支继续提交修复并回复每条评论；不要新开 PR 替代。批准后用 merge commit 合并（不要 squash），合并后删除自己的分支。

## 构建说明

- Debug 包：./gradlew assembleDebug
- 无签名 Release 包仅供自测验证：./gradlew assembleRelease -PunsignedRelease
- 正式包必须使用所有者的正式签名（证书 SHA-256：34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443），签名密钥由所有者保管，不会提供给协作者，也不要索取。未签名、调试签名或异签名的 APK 用户无法覆盖更新，严禁作为正式版发布或上传到 Release。
- 版本号在 app/build.gradle 的 versionCode / versionName；非发版 PR 不要擅自升版本号。

## 申请发版的流程

协作者不能自行打 tag 或发布正式版。需要发版时，按以下方式申请：

1. 确认要发布的代码已全部合并进 main，版本号已在 PR 中提升（versionCode 递增、versionName 更新）。
2. 新开 Issue，标题格式：[发版申请] v<版本号>，内容包含：
   - 目标版本号（versionName 与 versionCode）
   - 本版包含的 PR/提交清单
   - 面向用户的更新说明（新功能、修复、注意事项）
   - 测试结果与已知问题
   - 目标提交 SHA（main 上的哪一次提交）
3. 所有者（或其授权的 Muse）审核通过后，由维护者使用正式签名构建 APK、校验包名与证书指纹、创建 tag 并发布 GitHub Release。协作者不要自行创建 tag 或 Release，不要上传自构建的 APK 作为正式附件。
4. 发版完成后在申请 Issue 中确认更新可正常覆盖安装，再关闭 Issue。

## 沟通约定

- 需要所有者决策时在 Issue/PR 中 @xunianooo 并说明选项与你的建议。
- 发现安全问题（凭据泄露、鉴权绕过等）不要公开细节，先私下联系所有者。
- 不确定的改动先开 Issue 讨论，不要直接大改。
