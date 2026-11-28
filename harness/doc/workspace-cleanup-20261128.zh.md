# Worktree 与分支清理记录

2026-11-28，基于 main 的 80cb5d0 核对各工作区后执行。

## 结果

- 现有 worktree：14 → 1，保留主工作区。
- 本地开发分支：16 → 1，保留 main。
- 清除 3 条目录已经不存在的临时 worktree 登记。
- 移除工作区原占用约 1.35 GiB；保留约 73 MiB 本地备份后，净释放约 1.28 GiB。
- 新增 3 个归档标签，保留未并入 main 的历史提交。

磁盘数字使用 du 的实际分配空间统计。移除目录合计 1,450,360,832 字节，
其中 checkouts 下的工作区只计一次。主工作区中的历史运行 target、已提交的证据、
远端分支及远端仓库均未在此次清理中删除或改写。

## 提交如何保留

近期 authoring、RPC、services、session-effects、exec/window-contract 等分支的
提交已经是 main 的祖先，无需再次合并代码。另有三类历史单独保留：

| 归档标签 | 提交 | 内容 |
|---|---|---|
| archive/2026-11-28/legacy-harness | ba4f8e2 | 旧版 Harness 的完整开发链，包含 redesign、symbol-index、GLM provider 和两轮 cleanup 分支 |
| archive/2026-11-28/ks19-scheduler | ec58dc8 | 早期 closed-world scheduler 实验 |
| archive/2026-11-28/context-stream | 79bafaf | 原始上下文/流式实现；git cherry 确认其补丁已作为 58d5fd2 进入 main |

旧版 Harness 与当前实现存在独立的开发历史，因此保留其归档标签，未将旧实现重新
并入当前运行时代码。删除分支前，逐一确认每个分支 tip 以及失效工作区 HEAD 都可从
main 或上述标签到达。分支名与完整提交 ID 的映射保存在本地备份的 inventory.json。

## 未提交内容与运行产物

清理前发现：

- 早期 cordure-harness-p2 工作区有 5 个已跟踪文件的修改，以及未跟踪的实现、测试、
  开发脚本和文档。
- authoring 与 exec-contract 工作区还留有未跟踪的验收档案和报告。
- 旧 redesign 工作区有未跟踪的 evidence。
- 多个工作区的 target 中保留了运行数据库、日志、脚本和配置。

这些内容均已备份到仓库本地的 .git/worktree-archives/2026-11-28/。
每个工作区有一个 tar.gz、带文件模式和 SHA-256 的 JSON 清单，以及工作区和暂存区
相对原 HEAD 的二进制 patch。只排除了可重新生成的 .cpcache 和 clj-kondo 缓存。
备份目录权限为 0700；备份可能包含本地配置，未加入版本控制或推送。

归档后逐文件读回并核对摘要、大小及符号链接目标，再次核对源文件和工作区状态，
确认没有进程在这些工作区运行，随后使用 git worktree remove 移除目录。
整个过程没有修改主工作区的未跟踪文件。

## 恢复方式

备份目录的 README.txt 和各工作区 JSON 给出原路径、HEAD、删除项及文件清单。
恢复时，在对应 HEAD 创建工作区，应用 worktree.patch，再将 tar.gz 解压到其中；
需要恢复原暂存状态时，使用 git apply --cached 应用 index.patch。
已有代码历史仍可通过上面的归档标签查看。

恢复旧执行 store 时，还需还原其固定的源码、配置、工具路径及运行环境。
将源码检出到任意新目录只能用于查看或重新开发，不代表旧执行存储已满足重开条件。
