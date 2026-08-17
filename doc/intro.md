# Introduction to ca.jhuo/cordure

Cordure 是一个以不可变 Program、内容寻址 Root、Journal Fold 和显式边界
Intent 为基础的 Clojure 动态演进内核。运行中的请求固定到一个 Generation；
发布只原子切换 Generation Manifest，旧 Run 通过 Borrow Graph 保持其旧绑定，
直到 Drain 完成。

主要入口位于 `ca.jhuo.cordure`：

```clojure
(require '[ca.jhuo.cordure :as cordure])

(def log (cordure/memory-journal))
(def runtime (cordure/coordinator log))
(cordure/inspect-kernel runtime)
```

完整语义见 `code-as-data-architecture-v0.2.zh.md`；实现与每个 Phase Gate 的映射
见 `implementation-status-v0.2.zh.md`。边界资源必须通过 Dispatcher 消费已持久化
Intent，普通 Program 或 Reducer 不应直接执行文件、网络、进程或其他宿主 I/O。
