# v0.3 Soak 与性能基线

状态：本地开发机经验基线，不是生产 L3 证据。日期：2026-08-16。

验收入口为 `ca.jhuo.cordure.validation/run-cutover-soak!`。每轮通过公开 Coordinator 完成
Generation stage/ready/activate、旧 Run drain 和旧 Generation release；报告把确定性的语义
证据与非确定性的 wall-clock 性能分离。`:validation/report-id` 不包含耗时。

25 轮本地结果：

```clojure
{:iterations 25
 :journal/offset 302
 :max-live {:generations 2 :retained-generations 0
            :borrowers 1 :processes 0 :pending-intents 0 :outbox 0 :manual 0
            :roots 2 :blobs 2 :obligations 2}
 :final-live {:generations 1 :retained-generations 0
              :borrowers 0 :processes 0 :pending-intents 0 :outbox 0 :manual 0
              :roots 1 :blobs 1 :obligations 0}
 :valid-state? true
 :quiescent? true
 :validation/report-id
 "validation-report:sha256:47e884d0242397d3f2ca6e25a3936223bc410f87981879d65b596c0a1793b517"}
```

本机观测约为 81 ms/iteration。此前分段试跑观测到 25/50/100 轮约为
81/152/331 ms/iteration；500 轮在三分钟后主动终止。该曲线说明当前 pre-append
`invariant-errors` 对完整保留历史做扫描，成本随历史增长而非恒定。它是已登记的性能限制，
不能用 live-resource 有界性掩盖。

扩展 chaos runner `run-equivalent-effects-chaos!` 的 100 轮结果（seed `20260816`）：

```clojure
{:iterations 100
 :counters {:candidate-failures 14 :cutovers 86 :rollbacks 17
            :logical-timeouts 28 :coordinator-restarts 9
            :worker-crashes 6 :provider-failures 5}
 :journal/offset 1648
 :max-live {:generations 2 :retained-generations 0
            :borrowers 1 :processes 1 :pending-intents 0 :outbox 1 :manual 0
            :roots 2 :blobs 2 :obligations 2}
 :final-live {:generations 1 :retained-generations 0
              :borrowers 0 :processes 0 :pending-intents 0 :outbox 0 :manual 0
              :roots 1 :blobs 1 :obligations 0}
 :final-non-released-generations 1
 :manual-count 0
 :valid-state? true
 :quiescent? true
 :validation/report-id
 "validation-report:sha256:6b50f43c8fdb7d38a31c24b65faeda666eb57abb7458358dca139a073ece503e"}
```

该次约 64.5 秒、645 ms/iteration。它覆盖 Candidate/Provider/Worker 失败、Candidate Outbox、rollback、logical timeout 和 Coordinator
重建，但仍是本地经验数据；1000 轮目标环境长跑由 deployment evidence gate 强制，未在本机把
较短运行冒充长期 L3。

部署验收应至少运行：

```clojure
(run-cutover-soak! iterations {:max-ms-per-iteration deployment-limit})
```

并持久保存 JVM/CPU/内存、GC、存储类型、iteration 数、完整报告和失败阈值。生产 L3 需要在
目标环境运行长时基线；本文件只证明验收器、确定性报告和失败门已存在。
