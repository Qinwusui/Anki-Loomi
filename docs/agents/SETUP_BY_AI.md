# 新项目接入与 AI 一键初始化指南

本指南说明如何将本套工程规约套件快速接入任意新项目，并指导目标项目的 AI 自动完成仓库扫描、配置回填、技术栈白名单锁定与多工具按需桥接。

## 1. 开发者 3 步快速接入

1. **整包复制**：将 `AGENTS.md` 与 `docs/agents/` 目录完整复制到目标项目的仓库根目录（注意仅复制 `AGENTS.md` 与 `docs/agents/`，不要覆盖目标项目现有的 `README.md`）。
2. **确认忽略规则**：确保目标项目的 `.gitignore` 已包含 `/temp/` 与 `.worktrees/`。
3. **触发 AI 初始化**：在目标项目中打开 AI 编程助手，发送第 2 节的「AI 一键初始化指令」，通过交互式问答确认后即可投入使用。

## 2. 给目标项目 AI 的一键初始化指令

将以下指令直接发送给目标项目中的 AI 助手执行：

```text
请严格按照 `AGENTS.md` 和 `docs/agents/SETUP_BY_AI.md` 初始化本项目的 AI 工程规约：
1. 只读扫描当前仓库：
   - 检查 Git 主分支名称（main / master / prod 等）及分支保护现状；
   - 检查 .gitignore 中需要复制到 Worktree 的本地配置文件（如 .env、local.properties 等）；
   - 识别项目技术栈、构建工具、测试命令、Lint/静态分析命令、模块分层目录、日志设施、序列化与 DI 框架；
   - 检查是否已存在其他 AI 规则文件（如 CLAUDE.md、.cursor/rules 等）。
2. 先用交互式多选问答向我逐项确认：
   - 受保护主分支与默认构建/测试/Lint 命令；
   - 仅读取 `docs/agents/stacks/INDEX.md` 匹配当前项目的技术栈扩展（内置 11 套），确认：
     (a) 采用“物理裁剪”（删除未启用栈目录及多框架包中无关子文件，如 web_frontend 仅保留 react.md 或 vue.md），还是“保留整包/Submodule 同步上游仅靠白名单隔离”；
     (b) 若未内置，是否基于 `docs/agents/templates/stack_extension.md` 新建；
   - 是否需要启用其他 AI 工具桥接文件。
3. 经我确认后：
   - 回填 `AGENTS.md` 中的「项目覆写配置区 (Project Profile)」，并将「启用的技术栈扩展」从 `auto` 替换为精确路径白名单；
   - 若选择物理裁剪，清理所有未启用的技术栈扩展目录（以及多框架包内未使用的子文档）；
   - 如核心业务存在复杂状态机或不可妥协的队列/一致性约束，提示我后续可基于 `docs/agents/templates/domain_contract.md` 建立领域契约。
```

## 3. 多 AI 工具按需桥接片段（以 `AGENTS.md` 为唯一事实源）

为避免多份规则文件同时维护产生漂移， **禁止** 将规约正文复制到多个 AI 工具配置文件中，也 **严禁** 在桥接文件中要求 AI 启动时全量预读所有子文档。其他 AI 工具配置文件 **必须** 仅作为极简指针指向 [AGENTS.md](../../AGENTS.md) 并强制按第 7 节按需路由。

### 3.1 Claude Code (`CLAUDE.md`)

```markdown
# Claude Code 项目入口

本仓库以根目录 [AGENTS.md](AGENTS.md) 为唯一顶层事实源。
启动时**仅阅读** [AGENTS.md](AGENTS.md)；其余 `docs/agents/` 子规约 **必须** 严格遵循 `AGENTS.md` 第 7 节按需触发路由表在对应阶段精确加载， **严禁** 预读未触发文档或未启用技术栈。
```

### 3.2 Cursor (`.cursor/rules/`)

推荐拆分为「核心入口（始终挂载）」与「技术栈按后缀原生挂载（按需触发）」两份极简规则：

1. **`.cursor/rules/agents-core.mdc`**（始终挂载总纲，严禁预读）：

```markdown
---
description: 加载项目唯一顶层规约入口 AGENTS.md
globs: "**/*"
alwaysApply: true
---

本项目所有编码、架构、Git Worktree 隔离、构建验证与交互规范均以仓库根目录 `AGENTS.md` 为唯一入口。请仅遵循 `AGENTS.md` 中的「项目覆写配置区」与第 7 节按需触发路由表加载对应子文档，严禁预读无关文档。
```

2. **`.cursor/rules/stack-on-demand.mdc`**（按文件后缀自动按需加载对应技术栈细则，示例如下）：

```markdown
---
description: 编辑 Kotlin / Compose 文件时按需挂载对应技术栈细则
globs: ["**/*.kt", "**/*.kts"]
alwaysApply: false
---

当前正在处理 Kotlin/Android 代码，请按 `docs/agents/stacks/android_kotlin/README.md` 的子细则路由表，仅读取与本次改动匹配的细则文件。
```

### 3.3 GitHub Copilot / Windsurf / 其他助手

在对应自定义指令文件中写入：

```markdown
请始终优先阅读仓库根目录的 `AGENTS.md`，并严格遵循其第 7 节「按需读取纪律与触发路由表」按当前任务阶段精确加载 `docs/agents/` 子文档。严禁一次性全量预读无关文档或未启用技术栈。遇到不明确需求、新名词或架构重构时，必须先通过交互式问答与用户确认。
```
