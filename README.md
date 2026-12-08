# GTNH Monitor

面向 GTNH 2.9.2 的服务端 GregTech 机器监测 MOD。目标版本为 Minecraft 1.7.10、Forge 10.13.4.1614、GregTech 5.09.54.277。

当前工程可构建并在本地隔离服务端验证。机器数据采集、玩家网页、通知和账号绑定按[实施计划](docs/implementation-plan.md)继续接入。

## 构建

使用 JDK 25 和仓库中的 Gradle Wrapper。

~~~bash
./gradlew test build
~~~

当前服务端产物为 build/libs/gtnhmonitor-0.1.0-dev.jar。带 dev-dev 或 preshadow 后缀的 JAR 用于构建和开发。完整服务端集成以 GTNH 2.9.2 官方服务端包和 Temurin 26.0.2.1 为基线。

## 本地验证入口

当前提供回环 HTTP 存活接口、SQLite 初始化和控制台诊断。配置文件为测试实例的 config/gtnhmonitor.json。没有配置文件时使用以下默认值，数据目录默认位于 MC 实例的同级目录，命名为实例目录名加 -monitor-data。

~~~json
{
  "web": {
    "enabled": true,
    "bindAddress": "127.0.0.1",
    "port": 18080
  }
}
~~~

启动本地测试实例后，请求 http://127.0.0.1:18080/healthz。控制台执行 gtmon status 可查看 HTTP 和数据库状态，编辑配置后执行 gtmon reload 即可重新加载。新端口绑定失败时，原监听端口继续工作。数据库目录变更需要单独迁移。

正式雨云服务器的安装和重启步骤见实施计划。该服务器只通过 MCSManager 面板启停。
