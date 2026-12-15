# PureStream (`流光直播`) Git 分支管理与多智能体工作流规范

本文档定义 **PureStream** 仓库的 Git 分支生命周期、多智能体（Swarm / Subagent）并行隔离工作区协同准则，以及本机 CI 与版本发布的分支卫生红线。

---

## 1. 核心分支模型：主干唯一常驻（Trunk-Based Development）

1. **`main` 为唯一长期常驻分支**：
   - 仓库中**仅允许 `main`（及远端 `origin/main`）长期存在**。
   - `main` 必须始终处于**可编译、全量单元测试通过、随时可打包发版**的健康状态。
2. **历史里程碑由语义化 Git Tag 锚定，严禁以分支充当归档**：
   - 任何版本里程碑均通过带注释的不可变标签（`vX.Y.Z` 或预发布标签 `vX.Y.Z-rc.N`，如 `v1.0.0`、`v1.0.4`）标记。
   - 功能或修复分支一旦合入 `main`，其历史使命即告终结，**必须立即删除**，严禁留在本地或远端仓库中形成僵尸分支堆积。

---

## 2. 短生命周期分支命名规范

所有非 `main` 分支均为**短生命周期主题分支（Short-Lived Topic Branches）**，从最新 `main` 切出，命名统一采用小写短横线（`kebab-case`）前缀：

| 分支前缀 | 适用场景 | 命名示例 |
| :--- | :--- | :--- |
| `feat/<module>-<topic>` | 新增功能或跨平台能力 | `feat/player-media-session` |
| `fix/<module>-<issue>` | 缺陷、断流或崩溃修复 | `fix/huya-wup-fallback` |
| `perf/<module>-<target>` | 性能、内存、包体积与发热优化 | `perf/danmaku-sprite-cache` |
| `refactor/<module>-<topic>` | 无外部行为变更的结构重构 | `refactor/bridge-state-slice` |
| `docs/<topic>` | 架构白皮书、规范或文档修订 | `docs/branch-management` |
| `ci/<topic>` / `chore/<topic>` | 本机 CI 脚本、构建依赖与版本杂项 | `ci/local-prune-branches` |

---

## 3. 多智能体（Swarm / Subagent）并行工作区与合流即删纪律

在采用 Antigravity `/swarm` 或并行 `invoke_subagent`（`Workspace: "branch"` / `"share"`）进行多模块并发开发时，协调者与工作节点必须严格遵守以下四步闭环：

```mermaid
flowchart LR
    A["从 main 扇出独立工作树\n(feat/* | fix/* | perf/*)"] --> B["无重叠文件边界并发实现\n& 独立运行模块单测"]
    B --> C["协调者合并入本地 main\n& 运行全量本机 CI / 审查"]
    C --> D["立即删除已合并分支与 Worktree\n(git branch -d & worktree prune)"]
```

1. **按包边界零冲突切分分支**：每个并行 Worker 独占互不重叠的源码包与对应单测文件（包职责映射详见根目录 [`AGENTS.md`](../AGENTS.md)）。
2. **临时并行分支默认不推送远端**：本机多智能体并行工作树分支仅在本地创建与合流至 `main`，**非跨机器协作不得执行 `git push origin <topic-branch>`**，从源头杜绝远端临时分支污染。
3. **先落盘后销毁，合流即删（Merge-and-Delete）**：
   - 在销毁隔离工作区子智能体之前，必须确认其提交已完整合并入本地 `main`；
   - 合并入 `main` 验证通过后，**必须在同一任务收尾阶段立即清理已合并分支与失效工作树**，不得留待后续人工清理。
4. **远端仓库兜底保护**：GitHub 远端仓库（`Kasugano-bot/stream`）已开启 `delete_branch_on_merge = true`，任何通过 Pull Request 合并的远端分支均由服务端自动销毁。

---

## 4. 标准操作命令与自动化巡检

### 4.1 一键安全清理已合入 `main` 的分支（推荐）

项目本机 CI 脚本 [`scripts/local-ci.sh`](../scripts/local-ci.sh) 已内置安全分支清理命令（底层使用祖先检查与非强制 `git branch -d`，**自动保护 `main`、活跃挂载中的 Worktree 分支以及任何包含未合并提交的开发分支**）：

```bash
# 同步清理本地 + 远端 origin 上所有已完全合并入 main 的遗留分支，并清理失效 worktree
./scripts/local-ci.sh prune-branches

# 仅清理本地已合并入 main 的分支与失效 worktree（不访问网络）
./scripts/local-ci.sh prune-branches --local-only
```

> [!NOTE]
> 执行 `./scripts/local-ci.sh release vX.Y.Z` 本机发版时，脚本会在上传完 GitHub Release 资产后**自动触发 `prune-branches`**，确保每次版本发布后本地与远端分支列表始终干净。

### 4.2 手动开发合流与即刻清理标准序列

```bash
# 1. 从最新 main 创建短生命周期分支
git checkout main && git pull --ff-only origin main
git checkout -b fix/player-audio-focus

# 2. 开发提交并在本机执行完整 CI 验证
./scripts/local-ci.sh ci

# 3. 切回 main 合并后立即删除该本地分支（若曾推送过远端则同步删除远端分支）
git checkout main
git merge --no-ff fix/player-audio-focus
git branch -d fix/player-audio-focus
git worktree prune
```

### 4.3 分支健康状态自检清单

日常任务结束前执行 `git branch -a -vv && git worktree list`，合规状态下应满足：
- 本地分支仅剩 `* main`（除非存在明确尚未完成且未合入的进行中任务分支）；
- 远端跟踪分支仅剩 `remotes/origin/main`；
- `git worktree list` 无残留的已结束子智能体临时工作树。
