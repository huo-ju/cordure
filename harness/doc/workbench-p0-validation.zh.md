# 工作台 P0：目录绑定与刷新一致性

日期：2026-11-29。起点为 `c27c211`，接续[首轮工作台验收](workbench-validation.zh.md)。

## 修改后的行为

### 未确认请求绑定原数据目录

`harness.ready` 和 `system.info` 返回 `store/id`。执行宿主首次打开数据库时，在同一事务中持久保存
随机种子；公开身份由该种子与数据目录的真实路径共同生成。同目录重启或符号链接别名保留身份，
复制到另一目录、移动目录或在原位置创建新数据库会改变身份。旧数据库的只读记录连接不写入种子。

工作台的所有 HTTP 写请求、带 `path` 的导出和停止宿主请求必须携带匹配的 `X-Cordure-Store`。
身份缺失或不匹配返回 HTTP 409，校验失败的请求不会进入 stdio 宿主。只读请求和首次启动宿主
继续可用；可信 stdio RPC 不增加参数。

页面按目录分别保存所选会话与未确认请求。同一标签页用新连接链接切换到相同端口上的另一目录时，
更新密钥、清理旧显示状态并重新绑定目录；旧请求保留在原目录。重新连接原目录后，仍沿用原操作 ID
或输入 ID 核对重试。没有目录身份的旧版请求只提供查看原文，不会自动重发。

真实双目录测试让 A 接受输入后丢弃 HTTP 响应，再重启 A 并丢弃一次重试响应；持久队列始终只有
一个输入。随后在同端口切换到 B，旧身份请求被拒绝，B 的队列保持为空；重新连接 A 后恢复原选择和
请求，成功核对后清除提示，队列仍只有原输入。两个会话均保持暂停，整个测试没有模型调用。

### 已加载分页保留

会话列表刷新时重新读取到此前加载的最后 ID；该行被归档或移除时仍能覆盖原范围。
比较使用与 SQLite 二进制排序一致的 UTF-8 顺序，包含非 BMP 字符的合法 ID。
任务列表按此前加载的页数刷新。加载更多与自动刷新协调请求，避免相互覆盖；
切换归档过滤条件会重置分页，旧过滤请求的响应被丢弃。

### 晚到响应不覆盖当前选择

目录和宿主连接变更使旧请求上下文失效。切换任务或关闭详情立即使旧详情请求失效；
日志还核对输出流、偏移、执行次数与请求顺序。旧请求的错误提示也不会覆盖当前任务。
异步对话框与管理操作保留发起时的目录上下文，不能将旧参数提交到新目录。

较早的会话消息页可以补入历史内容，但不能替换较新的会话状态和操作记录。
运行信息查询只更新信息字段，宿主生命周期以有序通知为准。
浏览器恢复联网时主动重新连接事件流，并从持久记录恢复页面。

## 验证

| 检查 | 结果 |
| --- | --- |
| Harness 全量单元与集成回归 | 193 项测试、2373 项断言，零失败、零错误 |
| 身份、存储、RPC、消息页及会话迁移定向回归 | 25 项测试、259 项断言，全部通过 |
| Node 桥接与真实 Harness 进程 | 7 项测试，全部通过 |
| Chromium 浏览器流程 | 16 项测试，全部通过 |
| clj-kondo：src、test、dev/ca、integration、resources | 0 errors、0 warnings |
| 两个 EDN fixture 的独立 stdin lint | 0 errors、0 warnings |

定向测试包含在全量回归中，不重复累计。Cordure 内核生产源码没有改动。
浏览器检查覆盖原有工作流、两个真实目录切换、两标签页分页、Unicode 游标、旧请求查看，
以及人为延迟的详情、日志和生命周期响应。桌面任务页与窄屏运行状态截图已目视检查。

日志、源码哈希与截图位于本地 `harness/target/workbench-p0-20261129/`。
全量回归期间 Harness 与内核源码保持固定；期间最后修正的两个工作台文件另经完整浏览器回归。
`frozen-sources.json` 保存全量开始时的版本，`final-tested-sources.json` 保存 169 个最终源码、测试及配置
文件的哈希；`source-check-after-final-browser.json` 记录两轮之间仅有工作台前端与对应浏览器测试变化。
全量完成后，169 个最终文件逐一核对一致，Harness 与内核文件也与全量开始时一致；
`final-verification.json` 保存该核验以及全部测试结果，`full-harness-exit.txt` 记录退出码 0。
首次浏览器回归保留了断网恢复失败的 trace；另保留修复前运行信息响应覆盖停止通知的复现日志。
最终通过记录单独保存，不把早期失败或较早源码的结果算作最终通过。

可复现命令：

```sh
cd harness
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev/ca integration resources --cache false
clj-kondo --lint - --lang clj < test/fixtures/edn-required.source
clj-kondo --lint - --lang clj < test/fixtures/edn-types.source
cd ../workbench
npm test
npm run test:browser
```

真实 GLM 验收仍按用户要求延期，本轮没有服务探测或远程模型调用。本地脚本模型通过不代表
真实 GLM 验收通过；恢复条件与执行入口见[首轮验收记录](workbench-validation.zh.md#真实-glm-验收)。
