# 恋屿 / Loomi 运行说明

服务器只需要 Linux amd64 二进制、运行配置与数据。管理台和迁移脚本已嵌入二进制，无需 Go、Node 或源码。

## 首次运行

1. 将本地生成的 [loomi-server](../temp/loomi-server) 放到 [二进制目录](/opt/loomi/bin/)，权限 755。准备 [数据目录](/opt/loomi/data/) 和 [备份目录](/opt/loomi/backups/)，权限 700。将 [docker-compose.yml](docker-compose.yml)、[Caddyfile](Caddyfile) 和 [backup.sh](backup.sh) 放到 [/opt/loomi/](/opt/loomi/)。
2. 创建 [运行环境文件](/opt/loomi/.env)，权限 600。使用独立随机密钥。主密钥和数据分开保管，丢失主密钥将无法解密已有配置。
3. 域名解析到服务器，允许 TCP 80 和 10443 入站。Caddy 用 HTTP-01 申请证书，自动处理 WebSocket Upgrade。容器间使用 8080，宿主机无需开放该端口。
4. 在 [/opt/loomi/](/opt/loomi/) 执行 `docker compose config --quiet` 和 `docker compose up -d`。通过 HTTPS 10443 访问根路径和 [健康接口](https://n2nserver.liusui.xyz:10443/health)。首次登录后配置 SMTP。管理员创建成功后可同时移除两个初始管理员环境变量并重新创建服务容器。
5. 在宿主机安装 sqlite3 与 GNU find，配置每日任务 `30 3 * * * /bin/sh /opt/loomi/backup.sh`。脚本在线备份数据库并验证可读性，成功后删除 14 天前的同名格式备份。媒体目录需另行备份。恢复时先停服务，在空数据目录中放入快照并恢复媒体，避免混用旧的 WAL 文件。

| 环境变量 | 约定 |
|---|---|
| APP_MASTER_KEY | 随机 32 字节，支持 64 位十六进制或标准 Base64 |
| JWT_SECRET | 独立随机值，至少 32 字节 |
| ADMIN_EMAIL / ADMIN_PASSWORD | 首次创建管理员，密码至少 12 字节。重启不覆盖密码 |
| LOOMI_DOMAIN | 纯域名，无协议、端口或路径 |
| TURN_HOST / TURN_PORT / TURN_TLS_PORT / TURN_SHARED_SECRET | 宿主机 Coturn 域名、端口和同一共享密钥，端口默认 3478 和 5349 |
| LOOMI_PORT / LOOMI_DATA_DIR | Compose 固定为 8080 和 /data |
| MAP_API_KEY | [CARTO Basemaps 客户端密钥](https://carto.com/basemaps/apikey/)，供两人位置和共同足迹使用。缺失时地图配置接口返回 503，其他功能仍可用。 |

## 地图密钥

在服务器 [运行环境文件](/opt/loomi/.env) 中设置 `MAP_API_KEY`。变更后在 [部署目录](/opt/loomi/) 执行 `docker compose up -d --no-deps --force-recreate loomi-server`，再重新打开应用。普通重启不会重新读取环境文件。

登录后的 Android 客户端通过 HTTPS 请求 `/api/v1/meta/basemap`，仅在请求 CARTO 瓦片时添加密钥。地图服务商可看到客户端 IP 和请求的地图区域。密钥不写入 APK、地图样式和应用偏好，但登录用户仍可在设备端提取，应使用独立的客户端密钥并监控配额。此配置与管理台的其他地图服务配置相互独立。

## 位置共享升级

先升级服务端，再升级两台手机。升级前停应用服务，备份数据库和匹配的程序，使用 SQLite 的 `.backup` 与 `PRAGMA quick_check` 校验。第 7 版迁移会清空旧位置、天气及围栏状态，保留其他业务数据。旧版程序无法读取新结构，如需回滚，应先停止写入、单独保存新版数据，再评估恢复旧快照可能造成的数据丢失与旧位置重新可见风险。

新版 Android 在近况请求和 WebSocket 握手中声明 `X-Loomi-Location: 2`。旧版仅接收不含位置的近况。代理需保留该请求头。新端通过 `/api/v1/location/share` 获取和变更当前配对授权，向 `/api/v1/location/fix` 发送带版本和实际采样时间的位置。

## 验收验证 Checklist

- [ ] 两台已配对手机均更新后分别授权。仅城市时确认对方无精确标记，精确模式下打开地图，核对头像、采样时间、精度圈和跟随效果。
- [ ] 测试省电、静止、移动和切到后台，核对定位访问记录和同等时长耗电。断网撤回后恢复网络，确认旧点、距离和围栏提示被清除，其他设备不能凭旧授权恢复共享。

- [ ] 管理员登录后可查数据库、堆内存、在线设备和全局会话。普通用户只能管理自己的设备。踢出后原连接收到 `session.kick`，原令牌返回 401。
- [ ] 设置 SMTP 后实际收取验证码，修改配置无需重启。确认 TURN 客户端可建立中继、天气服务可返回当前气温。日志中不应出现密码、验证码、令牌或消息正文。
- [ ] 双端验证聊天断线补拉、广场隔离和个人账户越权拦截。冷静期写入返回 409，取消后可写，到期后可重新配对。
- [ ] 在独立目录恢复备份，核验配对、最近消息及账本余额。检查两容器健康、证书续期、常驻内存和磁盘余量。
