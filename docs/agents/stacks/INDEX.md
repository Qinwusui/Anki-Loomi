# 技术栈扩展二级路由清单

> **按需加载硬约束**：
> 1. **仅当** [AGENTS.md](../../../AGENTS.md)「项目覆写配置区」的「启用的技术栈扩展」仍为 `auto`（尚未初始化）或用户显式要求增删技术栈时，才允许读取本文件。
> 2. 若 `AGENTS.md` 已填写技术栈白名单， **严禁** 打开本文件。
> 3. 命中目标后， **仅允许** 打开与当前任务匹配的 1~2 个技术栈入口， **严禁** 遍历扫描或预读其他无关技术栈目录。

## 特征文件 / 任务触发路由表

| 项目特征文件或当前修改文件后缀 | 精确读取目标 | 覆盖范围 |
| :--- | :--- | :--- |
| `build.gradle*` + `AndroidManifest.xml` / `*.kt`（Android/Compose） | [android_kotlin/README.md](android_kotlin/README.md) | Android 分层/MVI/KMP、Compose、Koin/SPI、Gradle/协程 |
| `package.json` + `tsconfig.json` / `vite.config.*` / `*.ts` `*.tsx` `*.vue` | [web_frontend/README.md](web_frontend/README.md) | TypeScript、Web 安全/性能、React、Vue 3 |
| `pubspec.yaml` / `*.dart` | [flutter_dart/README.md](flutter_dart/README.md) | Flutter / Dart 跨端、空安全、Widget 生命周期 |
| `Package.swift` / `*.xcodeproj` / `*.xcworkspace` / `*.swift` | [ios_swift/README.md](ios_swift/README.md) | iOS / Swift / SwiftUI、`@MainActor` 与结构化并发 |
| `pom.xml` / `build.gradle*`（Spring Boot）/ `*.java` | [java_spring/README.md](java_spring/README.md) | Java / Spring Boot、DTO 隔离、构造器注入、事务与线程池 |
| `go.mod` / `*.go` | [go_backend/README.md](go_backend/README.md) | Go 后端、`cmd/internal/pkg`、`context` 与 Goroutine 生命周期 |
| `pyproject.toml` / `requirements*.txt` / `*.py` | [python/README.md](python/README.md) | Python / FastAPI、锁文件、类型注解、`asyncio` 防阻塞 |
| `*.lua` / `.luacheckrc` | [lua/README.md](lua/README.md) | Lua 5.x/LuaJIT、`local` 作用域、`pcall`、OpenResty/热更/嵌入式 |
| `platformio.ini` / 嵌入式 `*.c` `*.cpp` `*.h` | [platformio_embedded/README.md](platformio_embedded/README.md) | PlatformIO、HAL 解耦、ISR 五禁令、静态内存与防回绕 |
| `*.sh` / `*.service`（systemd）/ 主机 `/etc/` 运维任务 | [linux_ops/README.md](linux_ops/README.md) | Bash `set -euo pipefail`、`shellcheck`、防失联回滚、`systemd` |
| `Dockerfile*` / `docker-compose*.yml` / K8s / `Chart.yaml` / CI / `nginx*.conf` / `*.tf` | [devops_infra/README.md](devops_infra/README.md) | Docker/Compose、K8s/Helm、CI/CD、Nginx、Terraform/IaC、监控 |

> 若当前项目不在以上 11 套内置技术栈中，仅在需要新建扩展时读取 [技术栈扩展编写模板](../templates/stack_extension.md)。
