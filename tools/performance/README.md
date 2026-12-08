# 本地后端压测

使用正式构建的重混淆 JAR，在独立 Java 26 进程里启动监控 HTTP、认证和 SQLite。游戏线程由模拟采样源替代。压测不需要 Minecraft 登录、QQ 凭据或公网入口，也不读取现有服务器的数据目录。

## 执行

先正常构建 MOD。准备 Python 3.9 或更新版本、JDK 25 的 javac、Java 26 的 java 和相同版本的 Log4J API/Core JAR。执行：

```bash
python3 tools/performance/backend_load.py \
  --jar build/libs/gtnhmonitor-0.1.0-dev.jar \
  --javac /path/to/jdk25/bin/javac \
  --java /path/to/jre26/bin/java \
  --log4j-api /path/to/log4j-api.jar \
  --log4j-core /path/to/log4j-core.jar \
  --output .local/backend-load-report.json
```

脚本默认预热 8 秒并记录后续 45 秒，JVM 使用 4 个逻辑处理器和 384 MiB 堆上限。也可以调整 `--warmup` 和 `--seconds`。实例只监听系统分配的本机端口，SQLite 与测试会话写入脚本自己的临时目录。脚本退出后自动清理。

可加 `--display-pack .local/gtmon-assets-2.9.2` 纳入真实显示包的索引查询和图标缓存。脚本用请求返回的图标链接读取 PNG，并模拟同一会话的浏览器缓存。

## 工作负载与判定

- 用 1,000 台机器、100 个配方和 60 分钟历史数据初始化 SQLite。随后每秒发布 1,000 条机器观察并检查最后一批全部写入。
- 20 个客户端使用真实 HTTP 登录挑战获取各自的会话。模拟的游戏玩家确认步骤通过夹具调用正式认证服务。15 个客户端查看完整分页列表和详情，3 个查看当前告警，2 个查看历史和统计。每轮结束后等待 2 秒再读。
- 记录每个接口的 P95、P99 与错误计数，并统计已选机器的状态新鲜度、该 Java 进程占用的平均 CPU 核数、空载与结束强制 GC 后的堆差值，以及测量期间采样到的堆峰值。
- 通过要求所有请求成功、最后一批 1,000 台机器全部持久化、采样无已记录的丢失、状态新鲜度 P95 不超过 3 秒、GC 后额外保留堆不超过 128 MiB。运行时堆峰值另外报告。
- 如本机 Python 的 SQLite 提供 `dbstat`，同时报告指标表与索引大小，并按持续加载 1,000 台机器估算 30 天的指标桶占用。这是按桶数外推的单表估计，实际报告还取决于机器在线时间、状态变化、配方及故障记录。

这项测试覆盖后端吞吐与资源使用。面板渲染、真实世界的机器适配耗时和 GTNH 游戏线程的 P95/P99 需要另外验证。

如需定位分配来源，可加上 `--jfr .local/backend-load.jfr` 另跑一轮，并用同代 JDK 的 `jfr print --events jdk.ObjectAllocationSample` 查看。JSON 报告中的测量起止时间可用于排除启动、历史初始化和预热阶段。
