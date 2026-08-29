# Cordure 可观察等价合同 v0.6

状态：Frozen for v0.6 implementation
适用范围：单 Coordinator、有限无环依赖、可信 Journal/Root Store、所有效果经可信 Adapter。

本合同身份为 `:cordure/equivalence-v0.6`。本文是完整的当前合同，不依赖任何前身文档。
改变投影字段、终态集合、Module oracle grammar 或 Adapter 观察量必须产生新合同版本。

逻辑状态是 current Event schema 1 经 `kernel/evolve` 折叠后的权威状态；checkpoint 布局、
Journal offset、审计时间和运行时派生索引不是业务观察量。静止态必须通过 current invariant，
且 `pending-obligations` 为空；未知外部结果只能进入带证据的 `:manual-reconciliation`，不能猜测成功。

## 1. Oracle trace 版本

Module oracle 的唯一当前类型为 `:module/observable-trace-v3`。`:initial` 必须精确为空 map；
旧 trace 不得冒充 v3。

v3 包含 `:module/install`、`:module/observable-assoc-in`、`:module/status` 与：

`:module/install` 必须独立声明 exact `:borrower/holdings`：

```clojure
{:lease-ids #{...} :root-ids #{...}}
```

holdings 变化使用 exact `:module/borrower-holdings` step，携带
`:module/instance-id`、`:lease-ids` 与 `:root-ids`；oracle 不得从 Kernel Borrower 表抄回该值。

```clojure
{:op :module/transfer
 :source/module-instance-id source-id
 :target/module-instance-id target-id}
```

该 step 使用 exact grammar。source 与 target 必须已经由前序 install step 建立，二者必须
不同，source 必须已通过 `:module/status` 变为 `:retired`，且 source 尚无 transfer。
该 oracle 只表达可观察的 successor identity，不接收 spec 或 host，因此不推导 obligation/control
continuity。continuity 是已认证 upgrade command 在写入原子 upgrade Event 前，从已安装
source/target spec 和实际 obligation projector 验证的 admission fact；Journal replay 保留该已认证
transition。checkpoint admission 只重验 successor、record、control contract 与历史摘要的结构闭包，
不重新执行业务 projector，也不把不可验证的副本写入 trace 或持久 manifest。

fold 从这些独立字段构造：

```clojure
{:target/module-instance-id target-id}
```

并写入 source observable 的 `:module/transfer-manifest`。oracle 不读取 Kernel State、
ModuleRecord 或 handler 输出。

## 2. Kernel 与 Module observable

`kernel-spec-observe` 投影 Active/Retained Generation、Program、Build、binding snapshot、Root、
Run、Command、Intent、Receipt、Lease、Recovery、Outbox、Grant、Fence、Borrower 和未完成 obligation；
Candidate authority 独立投影，不得流入 Production effect observable。投影忽略
`:kernel/root`、`:journal/offset`、request tombstone 的物理布局及未被 Adapter 合同选中的外部标识。

每个 ModuleRecord 以 instance/spec/version/status、规范化 local observable、Borrower holdings、
Manual 状态和 `:module/transfer-manifest` 投影。transfer manifest 必须由上述独立 oracle trace 生成；
删除、改写或仅从真实 State 抄回 manifest 都不构成等价证据。

## 3. Adapter equivalence

每个 Adapter 必须声明 `contract/id`、输入 grammar、观察函数、忽略字段、幂等性、查询能力、
恢复分支和最坏终态。`reconcile!` 只有 `:applied`、`:not-executed`、`:unknown`、`:conflict`
四种判定；缺少证据不得解释为成功。

- Workspace 观察 canonical tree、mode/link policy 与 durable head，忽略临时目录、inode 和 mtime；
- Process 观察 process spec、interface/route/health 多重集和 writer fence，忽略 PID 与日志位置；
- Database 观察 schema/version、合同选择的记录、migration ledger 和 writer fence；
- Network/Emission 观察业务幂等键到 withheld/committed/compensated/manual 的终态与证据。

Candidate effect 投影到 Production observable 后只能 stutter。缺少幂等键、query、强 process identity
或真实持久后端时必须显式降级合同；`nil`、默认成功和无限重试不是降级合同。

## 4. P-equivalence

两个静止态满足 P-equivalence，当且仅当最终组件和依赖满足关系、surviving owner contribution、
provider readiness/teardown 顺序、新 Run binding、既有 Run snapshot、Kernel/Module observable 及
各 Adapter observable 均相等，且不存在合同外业务差异。

真实 State 含 transfer manifest 时，canonical trace 必须包含对应的 `:module/transfer` step。
删除、改变或无法独立生成 manifest 均必须使 P-equivalence 返回 false；加入正确 transfer step 后
必须返回 true。`p-equivalent?` 必须自行验证第一参数是具有 Program/Build/Journal closure 的有效静止
Kernel State；调用者构造两个相同 map 不构成证据。

旧 Run 始终使用开始时固定的 Generation/binding/root/fence；发布后新 Run 原子选择新 Generation。
一次 Run 不动态替换 provider。Module upgrade 是独立业务版本能力，并以原子 upgrade Event 与
transfer manifest 表达，不依赖旧部署格式 migration。

改变 transfer step 的字段、生成规则或终态观察位置必须再次升版。
