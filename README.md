# GTNH Monitor

GTNH 2.9.2 服务端机器监控。支持已加载区块内的 GT 机器、能耗与配方观察、SQLite 历史与统计、玩家网页，以及 QQ 官方机器人群聊和私聊通知。玩家客户端使用原整合包。游戏目标版本为 Minecraft 1.7.10、Forge 10.13.4.1614、GregTech 5.09.54.277，已使用本地独立 GTNH 服务端的 Temurin 26.0.2.1 验证启动。

[实施计划与验收范围](docs/implementation-plan.md)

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

Gradle 会从锁文件安装网页依赖并将 Vue 产物打包。Node 位于独立目录时可传入 `-PnodeBin=/path/to/node/bin`。当前可安装产物为 `build/libs/gtnhmonitor-0.1.0-dev.jar`。带 `dev-dev` 或 `preshadow` 后缀的 JAR 用于构建和开发。

`tools/smoke/verify_local_server.py` 面向已准备的本地隔离 GTNH 2.9.2 实例。程序通过回环端口验证并使用独立测试世界。真实 QQ 权限和实际账号发送需要联调，自动化测试使用模拟接口。

## 网页与权限

默认监听 `http://127.0.0.1:18080/`，在服务器本机使用或通过 SSH 本地转发访问。打开网页即可查看机器、配方、故障、静音规则和历史统计。通过 Tailnet 访问时，由同机 HTTPS 反向代理转发，`web.publicBaseUrl` 填写该 HTTPS 地址，玩家的访问范围由 Tailnet ACL 控制。雨云服务器启停只走 MCSManager 面板。

在网页注册并登录后，可以收藏机器、编辑共享标签和分组、确认故障、创建或取消机器及全服静音。静音暂停匹配的 QQ 通知，网页继续显示故障。在「我的账号」生成一次性码，由通过 Minecraft 正版验证的玩家在游戏内执行 `/gtmon account bind <码>`。绑定游戏身份后可在网页绑定 QQ。需要找回密码时，请服务器管理员提供控制台生成的一次性重置码，在网页登录入口重置。

监控管理员按游戏 UUID 独立授权。真实服务器控制台执行 `gtmon admin grant <游戏 UUID>` 授权，`gtmon admin revoke <游戏 UUID>` 撤销，`gtmon admin list` 查看名单。网站账号绑定获授权的游戏 UUID 后，可以管理配置、QQ 目标、投递诊断和用户会话。游戏 OP 与监控权限分别授予。

登录用户可查看共享操作日志和自己的个人操作日志。管理操作日志及其他账号的个人操作日志仅管理员可查。管理员执行故障确认等共享操作时，记录进入共享操作日志。日志保留期限随 `history.dailyRetentionDays` 设置，默认 180 天。

## 配置与常用指令

配置文件位于 MC 实例的 `config/gtnhmonitor.json`。不存在时按以下默认值运行。数据目录默认为与 MC 实例同级的 `<实例目录名>-monitor-data`。

~~~json
{
  "web": {"enabled": true, "bindAddress": "127.0.0.1", "port": 18080, "publicBaseUrl": ""},
  "sampling": {"intervalMs": 1000, "maxMachinesPerTick": 100, "budgetMs": 2},
  "history": {"eventRetentionDays": 30, "dailyRetentionDays": 180, "databaseBudgetMiB": 512, "backupIntervalHours": 24, "backupsToKeep": 2},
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

- 玩家执行 `/gtmon qq bind` 后在 QQ 私聊机器人发送 `/绑定 <码>`。也可在关联了游戏身份的网站账号中申请绑定码。
- 管理员创建群登记码，由目标 QQ 群的群主或管理员在群内发送 `@机器人 /绑定群 <码>`。群须允许机器人主动发送。
- `qq.route` 可选 `disabled`、`group_only`、`private_only`、`online_private_fallback_group`。默认先通知当前在线且已绑定玩家，无可用对象或全部确认未送达时发群。结果未知会显示在管理员的投递诊断中，避免重复推送。
- 同一机器、故障类别和接收者默认 10 分钟最多一次故障通知。历史仍保留实际故障。恢复通知发给此前成功收到该故障且仍启用接收的目标。

## 采集范围与显示资源

监控发现已加载区块里的 GT 机器，并保留已发现机器的最后观测。常规单方块和多方块在实际提交配方时采集，特殊版型可能只有基础状态、停机原因或进度。初次发现已经开工的机器可以展示可用进度和实际待输出，完整配方在捕获到加工提交后显示。未知或卸载的时间段不会计为已观测的停机。

中文名称、原版和 Modernity 图标由独立显示资源包提供。在服务器配置 `assets.path` 指向已解包的目录后执行 `/gtmon reload`。浏览器在「设置 → 外观」中选择图标材质包，选择保存在本机。图标随列表滚动和详情打开按需读取，内容不变时复用浏览器缓存。[显示资源包生成说明](tools/README.display-assets.md)

机器详情保留「复制坐标」，还可复制 `/gtmon tp <机器 UUID>` 到游戏聊天栏，或用「传送过去」移动已绑定且在线的游戏角色。两种入口由游戏服务器在机器附近检查地面、站立空间和障碍。安全落点不可用时会显示原因。跨维度也使用该维度的实际地形寻找落点。
