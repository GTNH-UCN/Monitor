# GTNH Platform Monitor

独立 Forge 1.7.10 服务端 Mod，使用 modId `gtnhplatformmonitor`。Gradle 运行 JDK 25，制品使用 Java 8 字节码。Forge 10.13.4.1614 和 GT5-U 5.09.54.277 沿用目标整合包的依赖。

## 本机验证

在本目录使用旧仓已存在的 Gradle 9.7.1 wrapper。首次构建需准备 JDK 和 Gradle 工具链及受许可的游戏构建依赖。可在隔离的 Gradle 用户目录复制已有缓存，并使用 `--offline`。

```bash
../gradlew -p . test build
../gradlew -p protocol test installDist
```

Mod 发行 JAR 为 `build/libs/gtnhplatformmonitor-0.1.0.jar`。独立协议和回放测试在 `protocol/build/reports/tests/test/index.html`。回放工具只接受显式回环地址，无需 Minecraft。将受控测试入口启动后，从本目录执行以下命令。夹具路径以相邻 Portal 仓为准。

```bash
protocol/build/install/gtnh-platform-game-protocol/bin/gtnh-platform-game-protocol \
  http://127.0.0.1:18140 "$(realpath ../../gtnh-portal/contracts/v1/game/fixtures/replay.json)"
```

临时测试入口如要求凭据，可在测试进程环境中提供 `GTNH_GAME_TEST_BEARER` 或 `GTNH_GAME_TEST_START_PROOF`。HTTPS 回放采用独立 PKCS12 信任库和客户端密钥库，由 `GTNH_GAME_TEST_TRUSTSTORE`、`GTNH_GAME_TEST_KEYSTORE`、`GTNH_GAME_TEST_TRUST_PASSWORD`、`GTNH_GAME_TEST_KEY_PASSWORD` 指定。回放工具报告状态和批次压缩字节数，数据库断言由接收端的集成套件执行。

## AE 本机跨进程模拟

在当前目录运行 `../gradlew -p simulator --offline test installDist`。使用上文的本机 mTLS 证书配置，在已开启模拟器的测试 Portal 中确认合成预演后运行下列命令。

```bash
simulator/build/install/gtnh-platform-game-simulator/bin/gtnh-platform-game-simulator \
  https://127.0.0.1:18140 /path/to/fixture.json /path/to/isolated-journal store
```

测试夹具根据已知的模拟网格、在线权限及网页已确认订单独立准备。运行前创建隔离对账目录。模拟器校验服务签发的许可与夹具完整相符，再消费执行意图。`accept` 仅报告接受，`store` 依次报告接受、完成和入库，`lose-receipt` 模拟提交后结果未知。命令只接受本机 HTTPS 地址，输出领取结果、模拟调用次数和作业标识。复用同一对账目录时保留已经消费的执行意图。

## 游戏端范围

启用采集需同时配置 `GTNH_PLATFORM_OBSERVATION=true`、`GTNH_PLATFORM_SERVER_ID`、`GTNH_PLATFORM_WORLD_ID`、`GTNH_PLATFORM_GAME_BUILD`、`GTNH_PLATFORM_GAME_ORIGIN`、`GTNH_PLATFORM_START_PROOF`，以及 `GTNH_PLATFORM_TRUSTSTORE`、`GTNH_PLATFORM_KEYSTORE`、`GTNH_PLATFORM_TRUST_PASSWORD` 和 `GTNH_PLATFORM_KEY_PASSWORD`。更换启动批次需要配置 `GTNH_PLATFORM_PREVIOUS_BOOT`。启动证明和密钥材料应由受保护的运行环境注入。

采集仅遍历已加载的方块实体，按 tick 预算轮询。Mixin 读取已有的本服机器 NBT 标识。缺失标识时记录覆盖缺口，重复标识或换型生成冲突目录事件。同一批次每台机器最多一条目录记录。首次观察、卸载后报告及持续采样满 1,200 tick 会重发目录，队列拒绝后可重试。收到 Forge 区块或维度卸载事件后，已核对身份的机器按有界遍历补发 `unloaded` 状态，使用实际卸载时刻，并切断前后的采样覆盖。游戏线程提交不可变观察，后台线程执行 HTTPS、gzip 与有界重传。恢复时后台读取完整的身份分页，检测重复位置、错误游标或作用于其他启动批次的内容。初次恢复未就绪时记录观测缺口，失联时只继续缓冲已有身份的安全观测。缺口消息保守覆盖队列溢出范围。Gson 由目标 Minecraft 环境提供。

拆机采集覆盖玩家沿 Forge 正常采掘路径成功移除已观测机器的情况。回调只读已加载区块的实体缓存。采掘返回和随后一整 tick 结束时的位置均需为空，确认时原维度与区块须保持加载，原实体已失效且身份相同，才同批上报 `removed` 和目录。该启动批次内同 UUID 再次出现时记录身份缺口并暂停可信观察。真实拆机、替换、取消及跨启动身份行为仍待实机验证。

独立游戏命令为 /gtnhbind <绑定码>。仅在观察已启用、显式设置 GTNH_PLATFORM_VERIFIED_GAME_IDENTITY=true、服务端启用 online-mode 且 Portal 允许验证链路时注册并可上报。命令只取当前真实线上玩家的 UUID，通过独立队列后台上报。上报结果未知时回到网页查看。提交绑定仍需原网页会话本人确认。

当前制品覆盖已知 GT 单方块及多方块状态、机器目录和采样覆盖。GT5-U 单方块加工扣能失败会记录相应的电力或蒸汽供能故障，成功扣能会恢复已观察到的同类故障。回调只接受已核对身份的机器，每批最多保存 512 条故障变化，身份缺失和批次溢出记录覆盖缺口。

GT5-U 单方块基础路径通过后，将同次调用确认的配方模板与提交放在同一批。模板记录选中配方声明的物料、数量、概率及免消耗物品。仅在同一机器的模板、并行数和加载代次一致且采样连续时允许延续加工段，Portal 按收到的覆盖区间和缺口最终分段。包含 NBT、通配元数据、替代流体或特殊槽的模板，以及自定义逻辑中无法确认选中配方的成功提交，都记录 `template_unavailable`。库存变化和实际排料还需独立观测。

原版 GT 真空冷冻机和蒸馏塔的普通加工路径也接入该模板协议。只在关闭批处理、同一次控制器检查内有唯一成功应用的配方、实际并行数可确认且最终输出仍来自该应用时采集。模板保留单份声明量，并行数单独传输。其他多方块成功提交记录模板覆盖缺口。

### AE2 库存证据

独立的库存读取边界默认关闭，正式 Mod 未注册该入口。它接收调用方已观察的原版 AE2 网格、登记网络与接入点、当前实例代次、在线玩家、明确的限时读许可及已分离的库存快照。只按当前网格 UUID 核对实例，拒绝过期、不完整或错代次的证据。物品与流体分别保留计量单位，许可成立时仅返回该快照。

真实接入仍需已核实的接入点登记、正向读策略和不触发 AE2 网络扫描的快照提供者。库存边界离线使用合成证据测试；真实样板读取、库存上行及授权失效链路仍待接入和实机验证。订单继续由独立本机模拟器验证。

真实游戏加载、插件组合和 JAR 对照、实际网络身份链路、多方块原生停机与恢复、特殊多方块配方及真实 AE 权限适配仍待实机验证或补齐。验证期间使用合成样本和本机回环。
