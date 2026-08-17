# v0.3 目标环境验收与外部阻塞项

状态：验收器已实现；目标环境证据未提供。独立复核按用户要求保持 pending。

## 可执行入口

本地或 CI 可直接运行确定性验证：

```bash
clojure -M -m ca.jhuo.cordure.validation soak 100
clojure -M -m ca.jhuo.cordure.validation chaos 1000 20260816
clojure -M -m ca.jhuo.cordure.validation evidence deployment-evidence.edn
```

可复制 `doc/deployment-evidence-template-v0.3.edn` 开始填写；模板故意全部为 pending/false，
未经目标环境填充时验收必定失败。

前两个命令失败时返回非零进程状态；报告 ID 不含 wall-clock。第三个命令不会根据“看起来像生产”
推断事实，而要求目标部署提交完整证据；缺少任一 Adapter、OS probe、长跑或性能阈值都会列出
所有 `:evidence/error` 并失败。

## Evidence EDN 最小结构

```clojure
{:coordinator/mode :single
 :journal {:fsync? true :failure-model "documented target failure model"}
 :root-store {:durable? true :failure-model "documented target failure model"}
 :catalog/id "catalog:sha256:..."
 :canonicalizer/version 1
 :acceptance/thresholds {:minimum-chaos-iterations 1000}
 :adapters
 {:workspace {:contract/id :target/workspace-v1
              :reconciliation/branches
              #{:applied :not-executed :unknown-queryable :unknown-unqueryable}
              :fresh-jvm-crash-matrix/passed? true}
  :process {;; 同上
            }
  :database {;; 同上
             }
  :network-emission {;; 同上
                     }}
 :candidate-boundary
 {:launcher/enforced #{:cpu :filesystem :network :process-count}
  :probes
  {:infinite-loop {:status :passed :evidence "..."}
   :memory-limit {:status :passed :evidence "..."}
   :fork-process {:status :passed :evidence "..."}
   :host-interop {:status :passed :evidence "..."}
   :path-traversal {:status :passed :evidence "..."}
   :network-egress {:status :passed :evidence "..."}
   :forged-grant {:status :passed :evidence "..."}
   :secret-non-disclosure {:status :passed :evidence "..."}}}
 :long-chaos {:iterations 1000 :valid-state? true :quiescent? true
              :unexplained-leaks 0 :pending-obligations 0}
 :performance {:limit-ms-per-iteration 100
               :observed-ms-per-iteration 80}}
```

实际文件不得只填写布尔值而丢弃原始日志。`:evidence` 应链接或嵌入：镜像 digest、内核/容器配置、
CPU/内存/GC、存储类型、kill 点、外部系统 query、业务幂等键、Receipt、Manual case 和清理结果。
本仓库的 schema gate 只检查证据完整性；证据真实性由目标 CI、制品签名和独立 reviewer 负责。

## 当前明确阻塞

下列事实需要用户指定并授权真实目标环境，不能由本地 JVM/mocks 合法替代：

1. 容器或 OS launcher 对 CPU、filesystem、network、process-count 的实际强制，以及 DNS、
   loopback、metadata service、fork 和 symlink 对抗结果；
2. 生产凭证注入方式和 Candidate 完全不持有 secret 明文的部署证明；
3. 真实数据库和 Network/Emission 系统在每个 crash window 的 idempotency/query/unknown 行为；
4. 目标 Journal/Root Store 的 fsync、原子 rename、介质恢复故障模型；
5. 目标硬件上至少 1000 轮（部署可提高阈值）的长时 chaos 和经批准性能阈值；
6. L5 独立复核签署。

因此这些证据到位前，E3/E8/E9 不能整体升为 L3，项目仍只能使用“面向论文同等效果的实现
原型”表述。验收器的存在不等于验收已经通过。
