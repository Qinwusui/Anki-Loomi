# Go 后端技术栈扩展规约

本扩展包为 [通用内核规约](../../../../AGENTS.md) 在 **Go 服务端 / CLI** 工程中的落地细则。具体 Web/RPC 框架与 Linter 配置以 [AGENTS.md](../../../../AGENTS.md)「项目覆写配置区」为准。

## 1. 启用核对清单

- **配置核对**：在 [AGENTS.md](../../../../AGENTS.md) 明确 Go 工具链版本、构建/竞态测试命令（默认 `go test -race ./...`）、静态检查命令（默认 `golangci-lint run`）与统一结构化日志库（如 `log/slog` / `zap`）。
- **模块与依赖**：必须提交 `go.mod` 与 `go.sum`，禁止使用未锁定版本的本地路径替换遗留在主干。

## 2. 包布局与接口设计

- **标准目录分层**：可执行入口放 `cmd/`，私有业务与内部实现放 `internal/`（强制编译期包可见性隔离），仅明确对外暴露的契约才放 `pkg/`。
- **小接口原则**：坚持“在消费者侧定义小接口，生产者返回具体结构体”； **禁止** 定义包含十余个方法的巨型接口， **绝不** 产生包循环导入。

## 3. `context.Context` 与 Goroutine 生命周期

- **`ctx` 第一参数铁律**：所有 I/O、数据库、RPC 与耗时操作函数， **必须** 将 `ctx context.Context` 作为第一个参数，并向下透传； **禁止** 将 `context.Context` 存为结构体字段。
- **禁止无监督 Goroutine**：启动任何 `go func()` 前 **必须** 明确其退出条件、取消路径（监听 `<-ctx.Done()` 或使用 `errgroup.WithContext`）及 `panic` 恢复边界； **严禁** 创建无退出机制的“发后即忘” Goroutine 导致协程与内存泄漏。
- **优雅停机 (Graceful Shutdown)**：所有 HTTP/gRPC Server 与后台 Worker **必须** 监听 `SIGINT` / `SIGTERM`，在超时窗口内停止接收新请求并等待在途任务收尾。

## 4. 错误处理、并发安全与验证门禁

- **错误处理**： **严禁** 使用 `_` 静默丢弃 `error` 返回值；传递错误 **必须** 使用 `fmt.Errorf("...: %w", err)` 保留调用上下文，判定错误类型 **必须** 使用 `errors.Is` / `errors.As`； **禁止** 在常规业务控制流中使用 `panic` 替代错误返回。
- **并发与资源释放**：
  - 并发读写共享 `map` 或切片 **必须** 使用 `sync.Mutex` / `sync.RWMutex` 或 `sync.Map` 保护；Channel **必须** 明确唯一关闭方（由发送方关闭），禁止向已关闭 Channel 发送数据。
  - 资源（文件、`rows`、`resp.Body`、锁）获得后立即使用 `defer` 释放；注意避免在 `for` 循环体内直接 `defer` 导致资源延迟到整个函数结束才释放。
- **日志与敏感信息**：统一使用结构化日志（如 `slog` / `zap`）， **严禁** `fmt.Println` 调试残留；Token、密码、私钥 **严禁** 打入日志。
- **门禁与第四级实测**：提交前 **必须** 运行 `go vet ./...`、`golangci-lint run` 与 `go test -race ./...`；第四级性能优化 **必须** 使用 `pprof`（CPU / Heap / Goroutine Profile）与 `go test -bench=. -benchmem` 输出优化前后同口径对比。
