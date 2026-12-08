# 0.4.11：丝滑体验升级、交互缺陷修复与真机核验记录

发行版本：主应用 **0.4.11 (15)** / LSPosed 模块 **0.3.18 (21)** / 内置 Root 载荷 **0.1.8 (9)**。

## 本轮主要变更

### 1. 地图动画、跟随镜头与 UI 渲染性能
- **平滑标记插值与方向圆点**（`MapMotion.kt`、`MapMarkerIcons.kt`、`AmapMapController.kt`、`OsmdroidMapController.kt`）：连续移动时使用 `ValueAnimator` 做 60fps 经纬度与航向插值，静止/移动切换为圆形/带方向箭头圆点；大距离瞬移自动直切不拖尾；`onPause()` / `retry()` 自动收敛至目标位姿。
- **无锯齿尾沿跟随镜头**（`FollowCameraThrottle`）：替换旧 350ms 丢帧节流，200–250ms 摇杆/路线高频更新不再出现一顿一窜或停下后丢最后一帧的问题。
- **根治全屏重组风暴与高频页面卡顿**（`HomeScreen.kt`、`Panels.kt`、`Dialogs.kt`）：隔离 `LiveStatusDot` 绘制层脉冲动画（`graphicsLayer`）、拆出独立 `BottomSimCard`、解耦跟随与标记流、在弹窗/面板内使用轻量 `distinctUntilChanged` 状态派生。

### 2. 摇杆、模拟控制与系统推送
- **摇杆防窜跳与原子帧更新**（`SimController.kt`、`SpeedCurves.kt`）：修复静止推摇杆首帧误用空闲期 `dt` 窜跳、暂停态拦截摇杆输入、`tickOnce()` 单次原子更新 `SimUiState`、`SpeedCurves.sineAt` 消除每帧闭包分配；摇杆主动推动时同步将 `reportIntervalMs` 下调至 `<= 250ms`。
- **LSPosed / Root 即时唤醒推送**（`ListenerPusher.kt`、`RequestPolicy.kt`）：由 `Thread.sleep` 升级为可唤醒等待，瞬移、摇杆起步、显著转向或提速时立刻唤醒推送线程，并按 `DeliveryBudget.nextIntervalDelayMs()` 精准等待受限于监听间隔的订阅方。
- **前台通知尾沿补发与异常防护**（`SimulationService.kt`）：通知节流加入尾沿补发，确保瞬移或摇杆停稳后必刷新至最新坐标/速度；统一 `teleport()` 与 `deliverControl()` 的后台 FGS 异常保护。
- **单源设置同步与防回弹**（`MockGeoApp.kt`、`HomeViewModel.kt`、`SettingsRepository.kt`）：移除 `HomeViewModel` 重复的 `controller.updateSettings` 收集、串行化速度写入、独立 `setLiveAltitude()`、参数重置改为单事务原子提交；`XposedEngine` 节流高频 `published` 日志避免冲刷诊断缓冲。

### 3. 悬浮窗、搜索、坐标与大字体适配
- **悬浮控制重做**（`JoystickOverlayService.kt`、`OverlayMath.kt`）：触控半径与视觉行程 1:1 对齐、起动/松手微震动、弹性回中动画、方向巡航锁定、靠最近侧边锚定折叠/展开与松手贴边吸附、零延迟单调调速（支持低至 `0.36 km/h` 且防 DataStore 异步回弹）、大字体（`fontScale >= 1.25`）防按钮裁切。
- **搜索与坐标输入增强**（`Panels.kt`、`Dialogs.kt`、`CoordinateInputParser.kt`、`AmapKeyStore.kt`）：搜索栏实时匹配本地收藏与历史，坐标识别卡片支持一键切换 `WGS84 / 高德 / 百度`；坐标解析支持 URL 编码参数、JSON、负值度分秒、Unicode 负号、弯引号及 `amapuri://` / `baidumap://` / `qqmap://` / Apple 地图链接，并排除普通地址门牌号误命中；`CoordinateDialog` 经度与纬度框均支持整段粘贴自动拆分。
- **大字体 UI 实机修复**（`HomeScreen.kt`、`Panels.kt`）：修复 `fontScale = 1.25` 下顶栏「高德地图」胶囊折行、底卡三按钮「瞬移到此 / 停止模拟」纵向裁切、摇杆移动标题 `km/h` 截断、模拟态重复准星按钮及坐标卡片 `WGS 84` 孤立换行问题。

---

## 核验范围

### 1. JVM 单元测试与静态检查
- 环境：JDK 17（Temurin 17.0.20.1+1）、Gradle 8.14.3、AGP 8.13.0。
- 全 6 模块单测：
  ```bash
  ./gradlew :core:model:test :core:route:test :core:data:testDebugUnitTest :core:engine:testDebugUnitTest :module:testDebugUnitTest :app:testDebugUnitTest
  ```
  结果：**`BUILD SUCCESSFUL`，275 项通过、0 失败、0 跳过**（`:core:model` 35、`:core:route` 55、`:core:data` 13、`:core:engine` 58、`:module` 72、`:app` 42）。
- 编译与 Lint：`:app:compileDebugKotlin` / `:app:compileReleaseKotlin` **0 warnings**，`:app:lintDebug` 与 `:app:lintVitalRelease` **0 errors**。

### 2. 公开发行包构建与安全校验
- 构建命令：`:app:assembleRelease :module:assembleDebug -PpublicBuild=true`。
- 发行目录 `releases/github-v0.4.11/`（不提交到 Git）：
  - `MockGeo-v0.4.11-app.apk`：**39,227,185 字节（约 39.23 MB）**，SHA-256：`489c82a8bf2b032f62c7f7b9fff851f6fee323d5c424cc011397ab12e9415f35`
  - `MockGeo-v0.3.18-module.apk`：**1,517,711 字节（约 1.52 MB）**，SHA-256：`45500b0ecc04c7ba0c38e15ad41e817ca40771a9c28fa3697fa554dc6e7c6e2f`
- 安全与完整性核验（对照 `v0.4.10` 基线）：
  - 非 debuggable、`ACCESS_MOCK_LOCATION` 保留、`extractNativeLibs=true`、`arm64-v8a` + `armeabi-v7a` 第三方 `.so` 逐字节未变；
  - 主包与模块签名证书 SHA-256 均为 `75c01ff1…3f02a1`（与 0.4.9 / 0.4.10 一致，支持覆盖安装）；
  - 全包与嵌套归档零私人高德 Key 残留；
  - 内置 Root 载荷 `payload.apk` 版本确认 `0.1.8`、无重复 `lib/`、反射入口类完整，`libmockgeo_root.so` 与 `loader` 已去调试段且 SHA-256 与 `manifest.properties` 匹配（原生 C++ 源码未改；因构建目录路径不同，Dobby 日志宏嵌入的字符串长度略有变化，与 `VERIFICATION_0.4.10.md` 说明一致）。

### 3. 真机实跑验收（Xiaomi 15 / Android 16 / SDK 36）
- 设备信息：Xiaomi 15（`24129PN74C`），Android 16（API 36），`1200×2670`，`520 dpi`，系统字体 `fontScale = 1.25`，KernelSU + LSPosed 2.2.1（API 102），加载模块 0.3.17。
- **帧率实测（`dumpsys gfxinfo com.mockgeo.app`）**：
  - 定点模拟运行 + 呼吸圆点（3s）：`1116` 帧，掉帧 `1` 帧（`0.09%`），P95 = `15ms`，P99 = `16ms`。
  - 摇杆巡航移动 + 60fps 标记插值 + 镜头跟随（2s）：`796` 帧，掉帧 **`0` 帧（`0.00%`）**，P99 = `6ms`，GPU P99 = `3ms`。
- **端到端交互实测**：
  - 地图选点 → 启动定点模拟 → 地图预览新目标 → 无缝瞬移 → 通知栏实时更新 → 停止恢复真实定位通过；
  - 悬浮摇杆巡航（`东 72° · 10.0 km/h`）：高德地图绿色方向圆点箭头实测精准指向 `72°`；右缘折叠（右边界对齐 `1200px`）、拖拽松手贴边吸附（右边界 `1174px`）、再次点击靠右展开均正常；
  - `运行状态`、`搜索位置`（含坐标粘贴识别与坐标系切换）、`模拟参数`、`路线模拟`、`偏好设置` 均渲染正常，全屏弹窗系统栏图标亮暗同步正常；
  - 实机发现的 5 处 `1.25x` 大字体 UI 细节已当场修复并重新打包通过。
- **跨应用独立探针（`scripts/device/run_normal_probe.py --duration-seconds 25 --require-flush`）**：
  - `ProbeActivity`（25s 持续定位投递 + 深度无痕标记校验）：**PASS**；
  - `LifecycleProbeActivity`（订阅生命周期、刷新与停止确认）：**PASS**。

---

## 未覆盖与遗留说明

1. **LSPosed 模块 0.3.18 / Root 载荷 0.1.8 的新唤醒路径未在重启后的真机 `system_server` 中实跑**：本次真机验证未重启手机（系统仍驻留 0.3.17 模块）；`ListenerPusher` 即时唤醒与 `DeliveryBudget` 精准休眠已由新增 JVM 并发单测覆盖，建议安装 0.3.18 并手动重启后确认体感延迟改善。
2. **纯 Root 系统接管复测**：Root 0.1.8 原生代码未变，无 LSPosed 驻留下的纯 Root 全量系统验收仍待单独安排。
3. **OpenStreetMap 实机动画与极端机型适配**：本次真机测试使用高德地图，OSM 60fps 标记插值及第三方 ROM 悬浮窗适配基于代码与单测验证。
