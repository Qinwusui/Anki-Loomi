# 通过 FRP 运行 Loomi

此部署将应用、SQLite、媒体和 Caddy 放到内网服务器，公网服务器保留 FRPS。客户端继续使用 `https://n2nserver.liusui.xyz:10443`，HTTP 80 用于重定向和证书续期。共享 TURN 服务独立运行。

## 当前布局

| 位置 | 目录与职责 |
| --- | --- |
| `wusui@192.168.5.18` | `/home/wusui/loomi`，运行应用、Caddy 和 FRPC 三个 Compose 服务 |
| `root@47.103.0.125` | 现有 FRPS 控制端口 `4433`，转发公网 `80/10443` |
| 原部署 | `/opt/loomi` 及原 Caddy 卷保留，原容器保持停止 |

将本目录中的 [Compose](docker-compose.yml)、[Caddy 配置](Caddyfile)、[FRPC 配置](frpc.toml) 和 [备份脚本](backup.py) 放入目标部署目录。另需准备：

- `bin/loomi-server`：迁移前正在运行的 Linux amd64 二进制。
- `bin/frpc`：现有服务器上的静态 FRP 客户端。
- `.env`：原应用配置，原样保留主密钥、JWT 密钥和供应商配置，权限 600。
- `frp.env`：仅包含运行时 `LOOMI_FRP_TOKEN`，权限 600，不提交到 Git。
- `frp-ca.crt`：与 FRPS 服务器证书匹配的公开 CA 证书。
- `data/`：SQLite 和媒体；`caddy/data/`、`caddy/config/`：原 Caddy 卷内容。
- [trend/](trend/) 与 data 同级，启动前由服务用户创建并设权限 700，挂载到 `LOOMI_TREND_DIR=/trend`。该目录包含七天距离样本和趋势授权，禁止备份、打包或随 data 做快照。恢复主库时使用空趋势目录，双方需重新同意。

部署目录、数据目录、备份目录和 Caddy 目录权限均为 700，由目标用户拥有。Compose 默认 UID/GID 为 1000，可通过 `LOOMI_UID`、`LOOMI_GID` 覆写。应用端口仅在 Compose 网络可达，FRPC 直接访问 Caddy，不向内网额外发布应用端口。

## FRPS 与校验

公网 FRPS 保留原转发规则，增加允许的 80、10443。控制连接使用服务器证书和 CA 校验。FRPS 以 `frps` 用户运行，证书位于 `/etc/anki-tailcat/frps/loomi-tls/`，目录权限 750，文件权限 640，组为服务所属组；更新证书时需保持该用户可读。FRPC 从私有环境文件读取认证值。迁移预检使用过 20443，正式 FRPC 不注册该端口。

在目标部署目录执行：

```sh
docker compose config --quiet
docker compose run --rm --no-deps frpc /app/frpc verify -c /etc/loomi/frpc.toml
docker compose run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
docker compose up -d --wait --wait-timeout 90
```

迁移前先在线快照预检。最终切换须停止旧应用写入，再用 SQLite 在线备份 API 生成独立快照，连同全部媒体复制到目标。目标停机导入，核对数据库完整性、外键及所有表记录数，再启动并验证暂存入口。最后停止原 Caddy，切换 FRPC 到公网 80、10443。两端不能同时作为写入服务。

## 备份与回退

目标用户的每日任务为：

```cron
30 3 * * * /usr/bin/python3 /home/wusui/loomi/backup.py --root /home/wusui/loomi
```

[备份脚本](backup.py) 包含 WAL 已提交记录，生成独立数据库快照并检查完整性，同时保存配套更新文件，并清理超过 14 天且名称匹配的数据库备份及配套更新文件。签名指纹通过本目录的环境文件传入，配置及停服恢复步骤见[第 14 版数据库说明](../README.md#应用更新与第-14-版数据库)。媒体、环境密钥和 Caddy 证书须另行保管。旧服务器的原数据和迁移快照继续保留。

公开新入口前失败，可停止目标服务并恢复原 Compose。新入口开放后，目标数据库成为唯一有效写入源；回退必须先停止目标写入，将最新数据库与媒体同步回原服务器，撤销 FRPC 的 80、10443 映射后再启动原服务，避免丢失迁移后的消息和其他变更。

## 验收验证 Checklist

| 检查对象 | 操作 | 预期 |
| --- | --- | --- |
| HTTPS 与 HTTP | 请求 `/health`、访问 HTTP 入口 | HTTPS 健康；HTTP 跳转保留 10443 |
| 数据迁移 | 核对数据库版本、完整性、外键及每表记录数 | 与冻结时原库一致 |
| 认证边界 | 未登录访问资料、管理接口及 WebSocket | 返回 401 |
| 原客户端 | 打开已有账号，检查配对、聊天历史、图片和附件 | 保留账号与历史，原地址继续可用 |
| 双端实时通信 | 发送消息，断网后恢复连接 | 通过新 FRP 路径正常同步 |
| 备份和重启 | 执行备份、查看 Compose 状态与每日任务 | 快照完整，容器健康，原容器停止 |
| 通话 | 双端尝试普通网络及受限网络通话 | TURN 单独检查；本次迁移保留原 TURN 设置 |

## 本次迁移验证记录

2026-12-16 完成迁移，最终停写约 19.2 秒。数据库版本 11，冻结时 31 张表、762 条记录及 53 个媒体文件（100,498,489 字节）核对一致，目标数据库完整性与外键检查通过。原服务端二进制、环境密钥、供应商配置及 HTTPS 证书沿用。

公网健康和管理台通过，受保护接口及未认证 WebSocket 均返回 401；HTTP 308 跳转保留 10443。目标三项服务运行，应用容器健康，均设置自动重启。首次目标数据库备份完整，每日任务已迁移。旧容器停止，旧数据目录保留并收紧访问权限。

备份的 WAL 与保留策略测试共 2 项通过，Compose、Caddy、FRPC 配置验证通过。迁移后已将生效的 TURN 主机及环境文件中的默认主机改为 `relay.cat.liusui.xyz`，端口保留 3479/5349，其余供应商配置和密钥不变。该域名与 TURN TLS 证书匹配；共享 TURN 服务无需重启，下一次通话获取新 ICE 配置。双端通话仍需实机验收。

迁移期间新增控制 TLS 证书的原路径不在 FRPS 服务用户可读范围内，曾导致共享隧道中断；已恢复并改为服务目录及服务组权限，443、8443 原映射和相关共享服务已确认恢复。
