# 恋屿 / Loomi 全栈架构与工程设计规范 (DESIGN_SPEC)

- **应用名称**：`恋屿 / Loomi`
- **Android 包名**：`com.anki.loomi`（`minSdk = 26` / Android 8.0，`compileSdk = 37` / `targetSdk = 37` / Android 17）
- **服务端公网入口**：`https://n2nserver.liusui.xyz:10443` / `wss://n2nserver.liusui.xyz:10443/ws`
- **默认设计基线**：[design-tokens.approved.json](../prototype/design-tokens.approved.json)（预设 `sakura-mist` 樱花柔雾粉）

---

## 1. Monorepo 目录结构

```text
anki_cw_wt_prototype/
├── prototype/                  # 零构建 HTML 样式工作台与批准的 JSON Tokens
├── docs/                       # 本架构规格与团队协作规范
├── server/                     # Go 服务端（含 embed Web 管理后台）
│   ├── cmd/loomi-server/
│   └── internal/{config,crypto,store,cache,weather,mailer,ws,httpapi,webadmin}/
├── deploy/                     # 二进制部署模板（docker-compose.yml, Caddyfile, backup.sh）
└── android/                    # Android 多模块 Gradle 工程（Kotlin + Compose + MVI + Koin SPI）
```

---

## 2. 视觉系统与设置页自定义主题

1. **默认 Token 映射**：`FluentGlassTheme` 从 `design-tokens.approved.json`（`sakura-mist`）初始化：
   - Light 主色 `#D9468F` / 辅助 `#8B5CF6` / 心动粉 `#F43F5E` / Mica 渐变 `#FFF0F6 -> #F3EEFF`
   - Dark 主色 `#FF7EB6` / 辅助 `#B794F4` / 心动粉 `#FF6B8B` / Mica 渐变 `#1F1221 -> #17132B`
   - 玻璃材质：`blurRadiusDp = 22`，`acrylicTintAlpha = 0.68`，`micaTintAlpha = 0.82`，`borderHighlightAlpha = 0.45`，`noiseOpacity = 0.035`，`legacyFallbackAlphaBoost = 0.22`
   - 圆角与间距：`cardCornerDp = 18`，`bubbleCornerDp = 15`，`pillCornerDp = 999`，`sheetCornerDp = 23`，`inputCornerDp = 16`，`pagePaddingDp = 18`，`cardGapDp = 14`，`navBarHeightDp = 65`
2. **Android 8–17 分级毛玻璃**：
   - API 31+（Android 12–17）：通过 `Haze` + 原生 `RenderEffect` 实现实时高斯模糊；
   - API 26–30（Android 8–11）：自动降级为 `acrylicTintAlpha + legacyFallbackAlphaBoost` 高质感磨砂 + 微噪点 + 高光描边。
3. **设置页内主题自定义 (`feature:settings`)**：
   - 支持切换 4 套内置预设（樱花柔雾粉 / 微软晴空蓝 / 极光薄荷青 / 琥珀暖茶金）、浅色 / 深色 / 跟随系统模式、主色与心动粉色板、模糊半径滑块、毛玻璃透明度滑块、卡片/气泡圆角滑块、全局字号缩放滑块，以及一键恢复默认；所有更改实时持久化至 `DataStore` 并即时刷新全应用 `FluentGlassTheme`。

---

## 3. Go 后端与 SQLite WAL 数据模型 (`server/`)

- **核心约束**：纯 Go（`CGO_ENABLED=0`）+ `modernc.org/sqlite`（WAL 模式、`PRAGMA foreign_keys = ON`、`PRAGMA busy_timeout = 5000`），Repository 接口抽象便于平滑替换 PostgreSQL；Go 进程内 TTL 缓存替代独立 Redis，单进程常驻内存目标 `≤ 90 MiB`。
- **核心表结构**：
  - `users`（`id`, `email` UNIQUE, `password_hash` Argon2id, `nickname`, `avatar_url`, `role` user|admin, `created_at`）
  - `email_codes`（`id`, `email`, `purpose` register|reset, `code_hash`, `expires_at`, `used_at`）
  - `user_sessions`（`id`, `user_id`, `device_id`, `device_name`, `device_os`, `refresh_token_hash`, `last_ip`, `revoked_at`, `expires_at`）
  - `couples`（`id`, `user_a_id`, `user_b_id`, `invite_code`, `love_start_date`, `status` pending|active|cooling_off|archived, `cooling_until`, `created_at`）
  - `partner_presence`（`user_id`, `couple_id`, `latitude`, `longitude`, `city`, `fuzzy_distance_only`, `battery_pct`, `is_charging`, `dnd_enabled`, `weather_summary`, `temp_c`, `geofence_label`, `goodnight_at`, `updated_at`）
  - `focus_sessions`（`id`, `couple_id`, `user_id`, `title`, `ends_at`, `active`, `created_at`）
  - `messages`（`id`, `couple_id`, `sender_id`, `client_msg_id` UNIQUE UUIDv7, `seq` INTEGER AUTOINCREMENT-style monotonic per couple, `msg_type` text|image|video|voice|sticker|markdown|quote, `content_md`, `media_id`, `quote_msg_id`, `recalled_at`, `read_at`, `created_at`）
  - `media_assets`（`id`, `couple_id`, `uploader_id`, `mime_type`, `size_bytes`, `storage_path`, `thumb_path`, `duration_sec`, `created_at`）
  - `plaza_posts`（`id`, `couple_id`, `author_id`, `title`, `content_md`, `media_ids_json`, `location_name`, `created_at`）
  - `plaza_reactions`（`id`, `post_id`, `parent_id` NULLABLE, `author_id`, `reaction_type` emoji|reply, `emoji`, `content`, `created_at` — 通过 `WITH RECURSIVE` CTE 查无限层级树）
  - `finance_accounts`（`id`, `couple_id`, `owner_user_id` NULL=共同资产, `pool_type` personal|shared, `name`, `balance_cents`, `currency`, `updated_at`）
  - `finance_transactions`（`id`, `couple_id`, `account_id`, `pool_type`, `operator_id`, `tx_type` expense|income|transfer, `amount_cents`, `category`, `note`, `receipt_media_id`, `occurred_at`, `created_at`）
  - `anniversaries`（`id`, `couple_id`, `title`, `calendar_type` gregorian|lunar, `date_str`, `lunar_month`, `lunar_day`, `remind_days_json`, `created_at`）
  - `daily_questions` & `daily_answers`、`time_capsules`（`unlock_at` 门禁）、`footprints`、`wish_items`、`cowatch_rooms`
  - `app_settings`（`key` PRIMARY KEY, `cipher_value` AES-256-GCM 密文, `updated_at` — 存储 SMTP、TURN、天气/地图提供方配置）

---

## 4. REST API & WSS 实时信令契约

- **认证与设备**：`POST /api/v1/auth/send-code`、`POST /api/v1/auth/register`、`POST /api/v1/auth/login`、`POST /api/v1/auth/refresh`（双 Token 旋转+重放检测）、`POST /api/v1/auth/reset-password`、`GET /api/v1/devices`、`DELETE /api/v1/devices/:id`（触发 WS `session.kick`）
- **情侣配对**：`GET /api/v1/couple`、`POST /api/v1/couple/invite`、`POST /api/v1/couple/join`、`POST /api/v1/couple/unbind`（开启 24h 冷静期只读归档）、`POST /api/v1/couple/unbind/cancel`
- **实时状态与专注**：`PUT /api/v1/presence`、`GET /api/v1/presence/partner`、`POST /api/v1/focus/start`、`POST /api/v1/focus/stop`、`POST /api/v1/ldr/nudge`
- **聊天与媒体**：`GET /api/v1/chat/messages?after_seq=`、`POST /api/v1/chat/messages`、`POST /api/v1/chat/messages/:id/recall`、`POST /api/v1/chat/read`、`POST /api/v1/media/upload`、`GET /api/v1/media/sign/:id`（15m HMAC-SHA256 签名）
- **广场 / 账本 / 纪念日 / 异地**：`/api/v1/plaza/posts`、`/api/v1/plaza/posts/:id/reactions`、`/api/v1/finance/accounts`、`/api/v1/finance/transactions`、`/api/v1/finance/summary`、`/api/v1/anniversaries`、`/api/v1/ldr/{daily,capsules,footprints,wishes,cowatch}`
- **WebRTC & 后台**：`GET /api/v1/webrtc/ice-servers`（动态签发复用宿主机 Coturn HMAC-SHA1 短期凭证）、`/api/v1/admin/settings`、`/api/v1/admin/devices`、`/api/v1/admin/health`
- **WSS `/ws`**：鉴权后支持 `last_seq` 增量补拉；事件类型：`chat.message`、`chat.ack`、`chat.focus`、`chat.urgent`、`presence.status`、`ldr.nudge`、`watch.sync`、`webrtc.signal`、`session.kick`、`plaza.event`、`finance.event`。

---

## 5. 二进制部署规范 (`<YOUR_SERVER_IP>`)

- 服务器 `/opt/loomi/` **只存放编译后的静态二进制、SQLite 数据库与运行时配置，严禁上传任何 Go 源码**：
  - `/opt/loomi/bin/loomi-server`（本地 Windows `go1.27.4` 交叉编译 `GOOS=linux GOARCH=amd64 CGO_ENABLED=0`）
  - `/opt/loomi/data/loomi.db` & `/opt/loomi/data/media/`
  - `/opt/loomi/backups/`（每日 03:30 热备，保留 14 天）
  - `/opt/loomi/.env`（`chmod 600`：随机 `APP_MASTER_KEY`、`JWT_SECRET`、`ADMIN_PASSWORD`、宿主机 Coturn `TURN_SHARED_SECRET`）
  - `/opt/loomi/docker-compose.yml`（`alpine:3.21` 挂载二进制 + `caddy:2-alpine` 占用 `:80` 签发证书并在 `:10443` 暴露 HTTPS/WSS）
