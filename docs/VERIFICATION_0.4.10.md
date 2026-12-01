# 0.4.10：缺陷修复与健壮性加固记录

发行版本：主应用 0.4.10 / 模块 0.3.17 / 内置 Root 载荷 0.1.7。

本版来自 2026-12-01 的代码复审，只修复缺陷、加固输入和去除重复实现，没有新增功能。**全部改动尚未在真机上验证**，以下“核验范围”只包括 JVM 单元测试和发行包构建校验。

## 本轮修改

### 1. 抖动叠加在 ±180° 经线 / 极点附近导致模拟中断（缺陷修复）

- `core/route/.../JitterWalker.kt`：`apply` 原先直接构造 `LatLng(base.lat + dLat, base.lng + dLng)`。基点经度接近 ±180°（或纬度接近 ±90°）且开启抖动时结果越界，`LatLng.init` 的 `require` 抛异常；`SimController` 的 tick 循环把它当成“位置更新失败”并主动停止，用户看到模拟自行停止。定点与路线模式都会经过该函数。
- 修复：使用已有的 `LatLng.normalizeLat/normalizeLng`，经度回绕、纬度夹取，其他位置行为不变。`LatLng.parse` 等输入路径本来就拒绝越界值，未改。
- 测试：`JitterWalkerTest` 新增 3 项（经线东/西两侧回绕、南北极夹取、在 180° 经线上 200 帧最大半径随机游走全部合法且不超出半径）；`SimControllerTest` 新增端到端用例（`LatLng(10, 180)` 开启 50 m 抖动定点模拟 30 s，保持 Running、无停止、全部快照在半径内）。

### 2. GPX 点名称覆盖轨迹名称（缺陷修复）

- `core/route/.../Gpx.kt`：解析时原把文档中第一个非空 `<name>` 当作轨迹名。若文件在 `<trk>` 之前有 `<wpt><name>…`，或轨迹点带 `<name>`，导入后的路线名称会变成该点名称。
- 修复：`wpt`/`trkpt`/`rtept` 内部的名称单独记录，只在没有 metadata/trk/rte 级名称时回落使用，因此 `exportWaypoint` 导出的单点文件仍能取回自身名称。
- 测试：`GpxTest` 新增 2 项。
- 遗留：`<metadata><author><name>` 这类作者名仍可能被当成文档名（与修改前相同）；如需严格区分，需要按元素栈判断父节点。

### 3. 读取设置时校验持久化值（健壮性加固）

- `core/data/.../SettingsRepository.kt`、`SettingsJson.kt`：setter 与备份导入都会校验范围，但从 DataStore 读取时只有步频做了夹取。设置文件损坏、被手工编辑或来自未来版本时，越界值会直接进入运行：`satellites=99`、`gps_accuracy_m=0` 会让 `SimConfig` 的 `require` 在每次 tick 抛异常；`sim_interval_ms=0` 会让模拟循环空转。未发现现有版本会写出越界值。
- 修改：新增 `AppSettings.sanitized()`，读取时统一夹取数值范围（非有限值回落默认），未知 `engineId`/`theme`/`mapProvider` 回落默认。各范围提取为 `AppSettings` 伴生常量，setter、JSON 导入、读取三处共用；`setStepCadence` 补上错误信息。对外接口不变。
- 测试：`SettingsRepositoryTest` 新增 3 项（损坏值被夹取/回落、合法值经 `sanitized()` 不变、setter 拒绝越界值且不写入）。

### 4. `JoystickVector.fromRaw` 夹取幅值（健壮性加固）

- `core/model/.../Data.kt`：原始输入超出单位圆时幅值 > 1，摇杆速度会超过设置值；NaN 输入会得到 NaN 向量。现幅值夹到 ≤ 1，非有限输入视为空闲。当前悬浮窗调用方已在外部夹取，现有 UI 不受影响，属于契约加固。
- 测试：`JoystickVectorTest` 新增 2 项。

### 5. 代码去重（行为预期不变）

- 新增 `core/engine/.../MockLocationAppOps.kt`：`ProviderEngine` 与启动自检 `PermissionChecker` 原各有一份相同的 `unsafeCheckOpNoThrow / checkOpNoThrow(OPSTR_MOCK_LOCATION)` 判断，容易出现“自检显示通过、引擎拒绝启动”的不一致，现统一调用 `MockLocationAppOps.isAllowed(context)`。
- `module/.../ListenerPusher.kt`：私有 `buildLocationResult` 与 `LocationDelivery.result` 是同一段反射，删除重复实现。原实现先找 `create`，找不到再找 `wrap`；`LocationDelivery.result` 取第一个名为 `create`/`wrap` 且参数为 `List` 的方法。AOSP 只提供 `create(List)`（`wrap` 参数为单个 `Location`，不匹配），结果相同。
- 该文件同时编入 LSPosed 模块和 Root 载荷，因此模块递增到 0.3.17、Root 载荷递增到 0.1.7。Root 原生加载器和钩子库源码未改。
- `RouteSimulator.traveled` 注释更正：该值始终是沿正向折线的位置，PING_PONG 回程时递减，而不是另计“反向距离”。无代码变化。

### 6. 文档

- README：单元测试命令补上 `:app:testDebugUnitTest`；新增 Windows 构建注意事项。
- `V041_COMPATIBILITY.md`、`V2_ACCEPTANCE.md`、`V4_ACCEPTANCE.md`：8 个指向 `../../_tools/*.log|txt` 的链接目标位于仓库之外，在公开仓库中必然失效，改为纯文本“工作区 `_tools/...`”说明并注明核对日期。

## 核验范围

### 单元测试

环境：JDK 17（Temurin 17.0.21+9）、Gradle 8.14.3、AGP 8.13.0。

```
./gradlew :core:model:test :core:route:test :core:data:testDebugUnitTest :core:engine:testDebugUnitTest \
  :module:testDebugUnitTest :app:testDebugUnitTest --continue
```

结果 `BUILD SUCCESSFUL`，JUnit XML 汇总 **231 项、0 失败**：app 15、core:data 12、core:engine 56、core:model 27、core:route 52、module 69。本轮新增的 11 项全部包含在内。

### 发行包

- 主包：`:app:assembleRelease -PpublicBuild=true`；模块：`:module:assembleDebug`（与以往发行一致，模块保持可读类名）。
- 发行目录 `releases/github-v0.4.10/`（不提交到 Git），仅主包、模块和 SHA256SUMS。
- 主包 39,152,849 字节（约 39.15 MB），保留 ARM 32/64 位。主包 SHA-256：`eafce522da16c5ff4b054ca82f28e20697cc75f37ed8c5cd1f8637260156f3eb`；模块 SHA-256：`607acba62f9b308a24567f0dbca2c31b05f61ecd4b440c3c5cf2cf76b911e41b`。
- `scripts/verify-release-apk.py` 以 0.4.9 发行主包为基线检查通过：非 debuggable、签名证书与既有版本一致、无私人地图 Key、第三方原生库未变、Root 产物摘要与内置清单一致、载荷版本为 0.1.7。在与基线相同的构建路径下，`libmockgeo_root.so` 与 `loader` 的运行段和程序头均与 0.4.9 一致，无需 `--allow-root-loader-change`。主包与模块签名证书 SHA-256 均为 `75c01ff1…3f02a1`，与 0.4.9 / 0.3.16 相同，可覆盖安装。

### Windows 构建注意

- 工程路径含非 ASCII 字符时，AGP 在配置阶段拒绝；加 `-Pandroid.overridePathCheck=true` 能编译，但测试进程对所有测试类报 `ClassNotFoundException`。本轮把源码复制到纯 ASCII 目录（排除 `.git`、构建输出、`releases` 与 `secrets.properties`）后运行，并与仓库逐文件核对一致。
- Root 载荷中 Dobby 的日志宏会把源码绝对路径编入 `libmockgeo_root.so`。在不同目录构建时，库的只读数据段长度随路径变化，校验脚本会判为“Root 运行段变化”。要与既有发行物逐段一致，需在与基线相同的路径 `D:/Desktop/fake-location/rebuild` 构建。
- 需 JDK 17；用 JBR 21 时纯 JVM 模块会报 `compileJava (17)` 与 `compileKotlin (21)` 目标不一致。

### 未执行

- Android Lint、instrumentation 与任何真机测试。模块与 Root 相关改动只有编译和 JVM 单测覆盖。

## 遗留风险与建议

1. 发布后应按 [0.4.9 核验流程](VERIFICATION_0.4.9.md) 在真机复测：标准模式开始/停止（`MockLocationAppOps`），LSPosed 模式 GPS 监听、一次性定位与 LocationResult 回调（`ListenerPusher`，需更新模块并手动重启）。
2. 建议在 `core/model`、`core/route` 的 `build.gradle.kts` 中加 `kotlin { jvmToolchain(17) }`，避免用 JDK 21 构建时出现目标不一致。本版未改构建脚本。
3. 复审时注意到但未改（无明确缺陷或改动面过大）：
   - `ListenerPusher` 因连续失败剔除监听器时不调用 `onComplete`（死亡的 Binder 由系统清理，存活但持续抛异常的情况未覆盖）。
   - `SimController.startRoute` 每次取速度都重新构造 `SpeedCurves.sine` 闭包，正确但有少量分配开销。
   - `RequestPolicy` 在 API 30 隐藏版 `LocationRequest` 上读不到 `getDurationMillis`（该版本使用 `getExpireIn/getExpireAt`），带时长限制的请求在 API 30 上不会按时长停止合成推送。需在 API 30 设备上确认后再改。
