# WPS Comate 反代供应商（dsh-connect-comate 移植）

本分支把 `dsh-connect-comate` 的「反代」形态移植进 All In：用 WPS 登录态（`wps_sid` Cookie）
把 `comate.wps.cn/llmproxy` 的模型以 OpenAI 兼容协议接进网关，供应商 ID 为 `comate`。

```text
客户端（OpenAI Chat / Responses / Anthropic Messages）
  -> All In 网关（路由 / 账号池 / Guard / 脱敏 / 账本）
  -> ComateUpstream（整理请求体 + 固定头 + Cookie）
  -> https://comate.wps.cn/llmproxy/v1/user/chat/completions（OpenAI 兼容 SSE）
```

## 与源项目的关系

| dsh-connect-comate（TS） | All In（Java） | 说明 |
| --- | --- | --- |
| `src/auth.ts` 读桌面端 `~/.wpscomate/config.json` | `ComateUpstream.normalizeCookie` / 账号池 | 手机端没有桌面配置可读，登录态改为用户粘贴 `wps_sid`；账号池沿用通用 `/api/auth/{provider}/add` |
| `src/catalog.ts`（本地目录） | 手动模型清单 `/api/auth/comate/add-model`、`sync-models` | llmproxy 没有目录接口，模型 ID 由用户维护 |
| `src/upstream.ts` 的 `prepareChatBody` | `ComateUpstream.prepareChat` | 强制 `stream:true`、`developer→system`、`tool_choice` 压平 |
| `src/multimodal.ts` | `ComateUpstream.sanitizeImages` | 裸字符串归一、假 base64 剥回 URL、不支持的媒体类型换文字说明 |
| `src/title-fix.ts` | `ComateUpstream.applyTitleBudget` | 标题请求预算下限 1024；Guard 开启时不抬高 |
| `src/upstream.ts` 的 `classifyUpstreamError` | `ComateUpstream.classify` / `errorJson` | 402/额度标记、会话失效、限流、404、5xx、其余 4xx |
| `src/shim.ts`（loopback 随机端口 + 进程内 secret） | `GatewayServer` 现有入站鉴权 | 手机端网关本身就是回环/局域网入口，不再叠一层 shim |

源项目对上游的全部事实（端点、头、`llm_types`、图片形状）都来自桌面端实测，本移植保留这些结论；
手机端未复测的部分在文末单列，不假装已验证。

## 使用

1. 浏览器登录 <https://www.wps.cn/>，F12 → Application → Cookies → `https://www.wps.cn`，
   复制 `wps_sid` 的**值**（也可复制整串 Cookie）。
2. 「供应商 → WPS Comate → 粘贴 wps_sid」。入池时只做形状校验（不可空、单行 ASCII、≤ 4096 字符），
   裸值会自动补成 `wps_sid=<值>`，完整 Cookie 原样保存。
3. 「添加模型」粘贴模型 ID，每行一个。Comate 的 ID 形如
   `41000207/deepseek/deepseek-v4-flash//public`，前缀随账号/地区变化；也可用
   `POST /api/auth/comate/sync-models {"text":"..."}` 批量写入。
   清单在卡片里是**逐条可编辑**的：改输入框后点「保存」即改名，点「删除」移除单条，「清空清单」清空整表；
   「管理模型清单」会重新读取服务端配置并聚焦第一条。写操作走
   `POST /api/auth/comate/models`，由服务端在当前配置上定点修改，不会用面板缓存覆盖别处刚改的内容。
4. 客户端用 `comate/<模型 ID>` 调用，例如 `comate/41000207/deepseek/deepseek-v4-flash//public`。

## 请求整形（发出去的字节）

- `stream` 一律为 `true`；客户端要非流式时由网关聚合（见下）。
- `messages[].role=developer` 改写为 `system`。
- `tool_choice`：
  - 对象 `{type:"none"}` 或字符串 `"none"` → 删掉 `tool_choice`，同时删掉 `tools` / `functions`；
  - `{type:"auto"|"required"}` → 字符串；
  - `{type:"function",function:{name}}` → 函数名字符串，缺名回落 `auto`；
  - 其他形状删除。
- 图片内容块：
  - `image_url` 裸字符串 → `{"url":"..."}` 对象；
  - `input_image` → `image_url`；
  - `data:image/*;base64,https://…`（假 base64 套 URL）→ 真实 URL；
  - 不支持的 media type（如 svg）、空 URL、非 data/http 源 → 换一条文字说明（否则上游会返回空正文）。
- 标题请求（system 含 `Create a concise title`）且 `max_tokens` 小于 1024 且 Guard 关闭 → 提到 1024。

## 请求头

每次推理请求发送：

```
Cookie: wps_sid=…
Accept: text/event-stream, application/json
User-Agent: WPSComate/2.0 (compatible; dsh-connect-comate)
Referer: https://comate.wps.cn/
X-Comate-Scene: localChat
X-Comate-Version: 2.0
X-Request-Id: <uuid>
X-Session-Id: <同一条 uuid>
```

不发送 `Authorization`（反代凭据只有 Cookie）。`Origin` 是 Android `HttpURLConnection` 的受限头，
设置也会被静默丢弃，所以这里不发，避免产生「以为发了」的假象。

## 失败分类

| 上游状态/正文 | 客户端状态 | `error.code` | 提示 |
| --- | --- | --- | --- |
| 402 或额度标记（`积分不足` / `quota exceeded` …） | 402 | `hard_credit` | 积分或额度不足 |
| 401，或正文含 `Offline user session not found` / `12153` / `session expired` | 401 | `session_dead` | 重新获取 wps_sid |
| 429 | 429（网关另有保护性冷却） | `soft_rate` | 触发限流 |
| 404 | 404 | `not_found` | 模型或接口不存在 |
| ≥500 | 原状态 | `server` | 上游服务异常 |
| 其余 4xx | 原状态 | `client` | 上游拒绝请求 |

上游正文一律不回显：错误体只放本地中文提示与 `upstream_status`。分类会先看脱敏前的片段
（仅本地使用，不进账本），再回落到状态码。

## 非流式客户端

Comate 桌面端只走 SSE，所以上游请求强制 `stream:true`。客户端要非流式时，网关把 SSE 聚合成一个完整的
`chat.completion`（content / reasoning_content / tool_calls 分片累加），与 WorkBuddy 共用
`aggregateForcedStreamChat`。聚合结果继续走中间件、Guard 与 Anthropic 出口转换。

## 账号管理接口

| 接口 | 用途 |
| --- | --- |
| `POST /api/auth/comate/add` | `{token, cookie?, name?}`：入池；裸 `wps_sid` 会自动归一 |
| `POST /api/auth/comate/add-model` | `{text:"每行一个"}`：追加模型 ID（去重） |
| `POST /api/auth/comate/models` | `{action:"list"\|"add"\|"rename"\|"delete"\|"replace", model?, to?, models?}`：改名（`model`→`to`，重名 409）、删除单条或批量（`model`/`models`，未命中 404）、整表替换（含空数组清空）；`rename`/`delete` 只在服务端当前配置上定点修改 |
| `GET\|POST /api/auth/comate/sync-models` | 带 `models`/`text` 时覆盖清单（显式空数组/空文本=清空）；不带时返回现有清单与说明 |
| `POST /api/auth/{provider}/remove` | 通用移除 |
| `POST /api/auth/{provider}/enabled` / `label` | 通用启停与备注 |

账号导出/导入沿用 `AccountTransferCodec`（已加入 `comate`），整机备份为通用配置备份。

## 验证

| 套件 | 覆盖 |
| --- | --- |
| `ComateReverseProxyOfflineTest` | Cookie 归一、请求体、tool_choice、图片整形、标题预算、失败分类、模型清单 |
| `ComateGatewayHttpTest` | 回环网关 + 回环上游：官方路径、Cookie/固定头、无 Bearer、强制流式、聚合、402/401/429/400 分类、入池/模型清单接口，以及模型改名/删除/替换/清空与冲突分支 |
| `tests/dashboard-comate-model-editor.cjs` | 面板逐条改名、删除、清空、失败保留输入与提示 |

```bash
./gradlew :app:offlineTest_ComateReverseProxyOfflineTest :app:offlineTest_ComateGatewayHttpTest
```

## 未在本机复测的部分

- `X-Comate-Scene` / `X-Comate-Version` 的取值沿用源项目实测（`localChat` / `2.0`），手机端没有重新抓包。
- 上游是否接受 `stream:false` 未验证；本实现不依赖它（一律流式 + 本地聚合）。
- 图片预签名上传链（源项目 `assets.ts`）没有移植：多数多模态模型接受 inline base64，失败时保留原文并
  按源项目的结论只做形状整形。
- 模型目录、额度查询、签到都不存在对应接口，面板不显示余额，也不做签到。
- 真实 `wps_sid` 的端到端验收需要在装有 All In 的设备上完成，属于发布前设备验收范围。
