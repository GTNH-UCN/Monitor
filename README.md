# GTNH Monitor

GTNH 2.9.2 服务端机器监控。支持已加载区块内的 GT 机器、能耗与配方观察、SQLite 历史与统计、玩家网页，以及 QQ 官方机器人群聊和私聊通知。玩家客户端使用原整合包。游戏目标版本为 Minecraft 1.7.10、Forge 10.13.4.1614、GregTech 5.09.54.277，已使用本地独立 GTNH 服务端的 Temurin 26.0.2.1 验证启动。

[实施计划与验收范围](docs/implementation-plan.md) · [Cloudflare Tunnel / Access 接入与运维指南](docs/cloudflare-tunnel-deployment.md)

## 构建和验证

使用 JDK 25、Node.js 24 和仓库中的 Gradle Wrapper。
显示包测试还需要 Python 3.10+ 和 Pillow。安装步骤见[显示资源包生成说明](tools/README.display-assets.md)。

~~~bash
./gradlew test build
npm --prefix web run test
npm --prefix web exec -- playwright install chromium
npm --prefix web run test:browser
python3 -m unittest discover -s tools -p test_display_assets.py
~~~

Gradle 会从锁文件安装网页依赖并将 Vue 产物打包。Node 位于独立目录时可传入 `-PnodeBin=/path/to/node/bin`。当前可安装产物为 `build/libs/gtnhmonitor-0.1.0.jar`（版本号见 `gradle.properties` 的 `modReleaseVersion`）。带 `-dev` 或 `-preshadow` 后缀的 JAR 用于构建和开发。

`tools/smoke/verify_local_server.py` 面向已准备的本地隔离 GTNH 2.9.2 实例。程序通过回环端口验证并使用独立测试世界。真实 QQ 权限和实际账号发送需要联调，自动化测试使用模拟接口。

## 网页与权限

默认监听 `http://127.0.0.1:18080/`，在服务器本机使用或通过 SSH 本地转发访问。打开网页即可查看机器、配方、故障、静音规则和历史统计。对外提供 HTTPS 访问时，推荐使用 Cloudflare Tunnel（`cloudflared --protocol http2` 出站连接，配合 Cloudflare Access 做外层身份认证，无需暴露服务器或 NAS 公网端口；详见[部署指南](docs/cloudflare-tunnel-deployment.md)），也支持同机 HTTPS 反向代理或经内网加密隧道（如 Tailnet TCP 转发）由另一台主机终结 HTTPS 并透传 `Host` 头；`web.publicBaseUrl` 填写最终对外访问的完整 HTTPS 地址（非 443 端口须带端口，不含末尾路径），访问控制与限流由前置 Access / 反代或 Tailnet ACL 负责。雨云服务器启停只走 MCSManager 面板。

网页前台每 3 秒刷新，后台每 15 秒刷新，低频元数据每 30 秒、详情历史每 10 秒更新。看板首次获取机器目录和实时状态，之后复用目录。超过 150 台时只渲染可见行和附近缓冲区。搜索、分组、跨屏连选和故障巡检使用完整数据，连续按 J/K 时只为最后停留的机器加载详情。故障列表、能耗排行和批量预览也按可见范围渲染。

静态文本资源缓存 Gzip 和弱 ETag，公共机器快照支持 Gzip 与 304。认证与坐标接口保持 `Cache-Control: no-store`，按内容寻址的图标可缓存一年。网页能识别外层 Cloudflare Access 授权过期并提示整页刷新验证。可查看[本机性能对照和复现步骤](tools/performance/README.md)及[浏览器测试方法](tools/performance/web.md)。

在网页注册并登录后，进入「我的账号」生成一次性码，由通过 Minecraft 正版验证的玩家在游戏内执行 `/gtmon account bind <码>`，再在网页绑定 QQ。完成两项绑定即可配置单机或多型号通知规则，通过机器详情的铃铛创建一次性提醒，以及使用收藏、共享标签和分组、故障确认、静音和「附近机器」等功能。每条规则可分别开关 QQ 和游戏内通知，快捷提醒默认开启两个渠道。全站长列表下拉支持中文、全拼与拼音首字母搜索。机器详情可筛选运行状态与故障记录，完整历史支持分页查看。需要找回密码时，请服务器管理员提供控制台生成的一次性重置码，在网页登录入口重置。

监控管理员按游戏 UUID 独立授权。真实服务器控制台执行 `gtmon admin grant <游戏 UUID>` 授权，`gtmon admin revoke <游戏 UUID>` 撤销，`gtmon admin list` 查看名单。网站账号绑定获授权的游戏 UUID 后，可以管理配置、QQ 目标、投递诊断和用户会话。游戏 OP 与监控权限分别授予。

完成两项绑定的用户可查看共享操作日志和自己的个人操作日志。管理操作日志及其他账号的个人操作日志仅管理员可查。管理员执行故障确认等共享操作时，记录进入共享操作日志。日志保留期限随 `history.dailyRetentionDays` 设置，默认 180 天。

### 机器巡检与批量编辑

- 「机器」支持列表、网格和各自的紧凑模式。首次打开默认使用紧凑列表，浏览器会保存布局与「显示全名」偏好。名称空间不足时优先保留别名和末尾编号，悬停或键盘聚焦可查看完整名称。
- 点击机器打开详情，按 J 或 K 巡检下一台或上一台，按 Esc 返回。点击「下一故障」在当前筛选结果内循环定位。
- 完成绑定后，使用「多选」或 Ctrl / ⌘ 点击选取机器，Shift 点击可连续选取。切换布局和筛选会保留选择。可批量设置公共分组、追加公共备注、调整个人收藏。提交前请核对筛选外的机器。每批最多 1000 台，请求体上限 64 KiB。同批操作一起生效，冲突时保留编辑内容供重新核对。
- 「通知与静音」分为通知规则与静音规则，原有账号绑定及可见性要求保持不变。

### 能耗流向与配方历史

「能耗流向」左侧按电压、右侧按注册表中的设备种类汇总，点击节点或流带查看具体机器。不同电压的电路组装机会合并，电路装配线单独显示。原型号隐藏和规则匹配仍使用精确型号。功耗取自运行快照，排除发电输出与已隐藏设备。未加载、缺测或超过一分钟的旧读数不参与功耗合计，电力与蒸汽分别统计。

从「历史与统计 → 配方历史」或机器详情的「本机配方历史」查询原料和产物。支持捕获的机器每次成功提交配方记一条，并行数量单列。基础功耗和时长来自单次配方模板，实际运行可能受超频和并行影响。提交记录不能证明已经排料，无法确认的结束时间显示为未知。

网页默认按连续加工段显示，可切换逐次提交，展开查看时间、平均间隔和理论加工量，或筛选同配方机器。配方或并行数改变、已观测到的停机、卸载、采集缺口和重启会分段。未观测到的短暂停顿不一定可识别，首末提交之间的跨度不代表实际工作时长。超过 60 秒未更新的运行快照标为状态未知。

首次加载本版会将 SQLite 结构升级至 v9。部署前请保留旧版一致性备份，旧版程序不能直接打开升级后的数据库。v7 状态观测仍按原策略保留，无法补出实际提交次数。v8 逐次提交分批转换为独立加工段，迁移期间可查新旧数据。每批核对无误后回收相应旧行。失败的旧批次会回滚，60 秒后自动重试，新提交可独立写入。机器拆除满 24 小时后，例行维护会随机器资料一起清理该机器的配方历史。

配方明细默认额外使用 1024 MiB 磁盘预算（`history.recipeBudgetMiB`，范围 128～8192），最多保留 30 天（`history.recipeRetentionDays`，范围 1～365）。常规历史沿用 512 MiB 预算。接近配方容量上限时按最旧块滚动淘汰，目标降至 90%。设置页显示配方用量、时间跨度、迁移进度及丢失计数。预算按有效数据估算，SQLite 会复用已释放的页，主文件不会立即缩小。部署时另为 WAL、迁移和默认两份整库备份预留磁盘。磁盘可用空间低于 64 MiB 时暂停写入配方明细，空间恢复后继续。等待期间队列最多容纳 8192 条提交，溢出会显示采集缺口。

## 配置与常用指令

配置文件位于 MC 实例的 `config/gtnhmonitor.json`。不存在时按以下默认值运行。数据目录默认为与 MC 实例同级的 `<实例目录名>-monitor-data`。

~~~json
{
  "web": {"enabled": true, "bindAddress": "127.0.0.1", "port": 18080, "publicBaseUrl": ""},
  "sampling": {"intervalMs": 1000, "maxMachinesPerTick": 100, "budgetMs": 2},
  "history": {"eventRetentionDays": 30, "dailyRetentionDays": 180, "databaseBudgetMiB": 512, "recipeBudgetMiB": 1024, "recipeRetentionDays": 30, "backupIntervalHours": 24, "backupsToKeep": 2},
  "qq": {"enabled": false, "serverName": "GTNH", "route": "online_private_fallback_group", "cooldownSeconds": 600, "aggregateWindowSeconds": 10, "sendRecovery": true, "botMessagesPerMinute": 20, "targetMessagesPerMinute": 10, "allowedFaultKinds": ["ELECTRIC_POWER_LOSS", "STEAM_SUPPLY_LOSS"], "queueMaxAgeMinutes": 30}
}
~~~

| 指令 | 用途 |
| --- | --- |
| `/gtmon help` | 查看当前角色可用指令 |
| `/gtmon account bind <码>` | 验证网站账号所绑定的游戏身份 |
| `gtmon account reset <网站用户名>` | 在真实服务器控制台生成网站密码重置码 |
| `/gtmon status` | 查看 HTTP、数据库、机器和 QQ 状态 |
| `/gtmon config get <组.字段>` | 查看有效设置 |
| `/gtmon config set <组.字段> <值>` | 校验、保存并热应用配置 |
| `/gtmon reload` | 重新加载配置、凭据和资源包 |
| `/gtmon web restart` | 单独重建网页监听器 |
| `/gtmon storage backup` | 创建监控数据库的一致性备份 |
| `/gtmon coverage` | 查看 GT 适配型号统计，详情见管理接口 |
| `/gtmon qq bind`、`status`、`unbind` | 自助绑定、查看状态与解绑 |
| `/gtmon qq group-code [群别名]` | 管理员创建群登记码 |
| `/gtmon qq test <群别名或游戏 UUID>` | 向已启用目标发送显式标记的测试通知 |

数据库目录可通过 `storage.dataDirectory` 指定，需位于 MC 目录外。修改目录需离线迁移。网站账号及操作日志与监控数据一起持久化到 `monitor.db`。从旧的游戏登录码版本升级时，旧管理员授权保留，旧网站会话失效，绑定相同游戏 UUID 后可恢复其收藏与 QQ 关联。SQLite 在线数据库不纳入 World 的直接文件归档。监控备份进入数据目录中的 `backups`，按本 MOD 的配置轮换。

## QQ 官方机器人

在已决定启用机器人且确认该 AppID 的事件消费归属后，在实例的 `config/gtnhmonitor-secrets.json` 写入 `appId` 和 `clientSecret` 两个字符串字段。Linux 只授予文件所有者读写权限。密钥不出现在普通配置、控制台指令或网页。配置 `qq.enabled` 后执行 `/gtmon reload`。QQ 使用出站 WSS 接收事件，经 HTTPS 发送主动消息。

机器通知统一显示北京时间（`Asia/Shanghai`），精确到秒，无需设置服务器时区。群聊使用 QQ 自定义 Markdown，无需配置模板。仅当平台明确拒绝 Markdown 格式或权限时，原投递才会重新排队并切换为纯文本。补发同样受限流、停用和过期检查约束。该投递后续重试和重启后均沿用纯文本，其他群通知仍优先使用 Markdown。首次初始化 QQ 存储时会自动为 `qq_delivery` 增加 `plain_fallback` 列，已有记录默认未降级。私聊使用纯文本。绑定回复和主动通知测试仍使用普通文本。

每条通知最多展示 8 个条目，逐项列出机器、原因、位置和时间。恢复时显示持续时长。规则名称和详情有独立标签。复制对应机器下方的 `/gtmon tp <机器 UUID>` 到游戏聊天栏即可尝试安全传送。机器已移除时省略指令，区块卸载时需等区块重新加载。

- 玩家执行 `/gtmon qq bind` 后在 QQ 私聊机器人发送 `/绑定 <码>`。也可在关联了游戏身份的网站账号中申请绑定码。
- 管理员创建群登记码，由目标 QQ 群的群主或管理员在群内发送 `@机器人 /绑定群 <码>`。群须允许机器人主动发送。
- 服务器 `qq.route` 控制内置故障和沿用服务器设置的旧规则，可选 `disabled`、`group_only`、`private_only`、`online_private_fallback_group`、`private_and_group`。默认先尝试通知当前在线且已绑定的玩家。没有可用的私聊目标，或所有私聊都失败、结果未知时，回退到群聊。显式设置了发送方式的规则依照各自的设置。选择 `disabled` 会停用所有 QQ 通知。
- 同一机器、故障类别和接收者默认 10 分钟最多一次故障通知。历史仍保留实际故障。恢复通知发给此前成功收到该故障且仍启用接收的目标，并按目标在 `aggregateWindowSeconds` 聚合窗口内自动跨批次合并（单批最多 512 条），避免集群同时恢复供能时刷屏或触发限流拆单。
- 自定义规则可以分别开启 QQ 和游戏内通知。仅本人时，QQ 私聊可以在游戏离线时接收，游戏内消息只私发给在线的创建者。全员 QQ 私聊面向游戏在线且已开启 QQ 接收的玩家，游戏内发送到公共聊天。规则选择 QQ 优先私聊时，无可用私聊对象或私聊全部确认失败才回退到已登记的群。群成员可以看到回退的消息。
- 「通知」在触发时提醒，「故障」还会在网页显示故障状态和历史。一次性规则在至少一个渠道接下发送任务后自动删除。静音期间会保留规则，在条件仍满足时重试。内置白名单故障与开启游戏内通知的规则按各自范围发送，适用时附可点击的 `[传送]` 链接。

## 采集范围与显示资源

默认每秒采样一次，按 tick 分摊采样和已加载区块复查。设置页可查看采样、发现、Mixin 回调的耗时及写入积压。监控发现已加载区块里的 GT 机器，并保留已发现机器的最后观测。常规单方块和多方块在实际提交配方时采集，特殊版型可能只有基础状态、停机原因或进度。初次发现已经开工的机器可以展示可用进度和实际待输出，完整配方在捕获到加工提交后显示。未知或卸载的时间段不会计为已观测的停机。

中文名称、原版和 Modernity 图标由外置显示资源包提供。将已解包的目录安装到监控数据目录下的 `assets/`，或通过 `assets.path` 指定其他位置。已经在运行的新版 MOD 可用 `/gtmon reload` 加载资源包。玩家在「设置 → 外观」中选择图标材质包，偏好保存在当前浏览器。图标随列表滚动和详情打开按需读取，内容不变时可复用一年缓存。[显示资源包安装与生成说明](tools/README.display-assets.md)

在机器详情可以复制坐标，也可以从「传送」的下拉菜单选择「复制传送指令」，将 `/gtmon tp <机器 UUID>` 粘贴到游戏聊天栏。完成游戏与 QQ 绑定后，也可点击「传送」，移动当前网站账号绑定且在线的游戏角色。两种入口共用同一套安全落脚点算法，均可供普通玩家使用：目标维度和区块须已加载，站立两格内禁止出现方块实体（排除线缆、管道、机器与盖板等）和碰撞障碍，脚下要求平整稳固的完整方块或防刷怪下半砖支撑，并通过有界连通性校验排除露天/玻璃顶或封闭的多方块中空腔体（同时兼容 5×5 带门洁净室），优先落在机器正面通道与普通地面并自动朝向机器落地；找不到安全落点时会提示原因。
