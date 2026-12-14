# KernelSU 自适应图标修复模块（KSU Adaptive Icon Fix）设计文档

- **日期**：2026-12-06
- **目标设备与系统**：Android 12–17（首发实测设备：Xiaomi 13 Ultra / Evolution X 12.4 / Android 17 + KernelSU + ReZygisk）
- **工程目录**：`ksu-adaptive-icon/`
- **模块 ID**：`ksu_adaptive_icon`

---

## 1. 背景与目标

### 1.1 问题背景
在原生 Pixel Launcher、AOSP Launcher3、第三方桌面以及系统界面（最近任务、系统设置）中，大量国产应用（如 TIM、闲鱼、迅雷、MIUI 相机、微信输入法、夸克等）存在两种典型的图标显示缺陷：
1. **满底色边界被套白边**：应用仅提供旧版非自适应位图（或把实心圆角矩形硬塞进白底 `AdaptiveIconDrawable`），导致彩色图标外圈多出一圈突兀白边并被缩小。
2. **白底双层套娃、Logo 极小**：应用原图本身是“白底 + 中间彩色 Logo”（部分带浅灰圆角描边），但未按自适应规范适配，被桌面再次缩小并套上第二层白圈，导致主体 Logo 明显偏小。

### 1.2 核心目标
- **刷入即用、零 LSPosed 依赖**：打包为单个标准 KernelSU / Magisk Zygisk 模块（`.zip`），用户安装 KernelSU + ReZygisk / Zygisk Next 即可直接刷入生效。
- **全场景覆盖且极致轻量**：覆盖 Pixel Launcher、任意第三方桌面（自动发现）、SystemUI（最近任务等）与 Settings，同时对所有普通第三方 App（微信、游戏、金融等）第一时间 `dlclose` 卸载，零驻留、零耗电、无 Xposed 检测面。
- **双策略自动识别与无感修复**：自动区分“满底色边界型”与“白底套娃偏小型”，不误伤正常自适应图标（如 Google 地图、Chrome、Gmail）。
- **零常驻 KSU WebUI 调试面板**：仅在 KernelSU 管理器内打开时运行，平时 0 内存 / 0 CPU；支持查看每个被检测 App 的分类结果与诊断原因、按包名排除或强制指定策略、微调缩放比例、一键刷新桌面图标缓存。
- **纯 Mac 本地闭环开发与验证**：不依赖 Ubuntu 或 AOSP 源码树，在 Mac 上完成 Gradle + NDK 编译、单元测试、ADB 推包安装与截屏验收。

### 1.3 非目标与反目标（Non-Goals / Anti-Goals）
- **非目标**：不提供外部图标包替换功能；不强制修改 Material You 单色主题图标；不适配 MIUI / HyperOS 等自带魔改主题引擎的桌面。
- **反目标**：禁止注入普通第三方 App 进程；禁止常驻独立后台轮询进程；禁止依赖 Pixel Launcher 混淆内部类（如 `BaseIconFactory` 混淆名）。

---

## 2. 技术路线对比与选型

| 方案 | 原理 | 优点 | 缺点 | 结论 |
| --- | --- | --- | --- | --- |
| **方案一：独立 Zygisk + LSPlant + KSU WebUI** | Zygisk 仅注入桌面/SystemUI/Settings，初始化 `LSPlant` 加载内嵌 DEX，Hook 公开 Framework 图标 API | 无需 LSPosed；非目标进程直接 `dlclose` 零驻留；不依赖混淆类；实时生效；WebUI 零常驻 | 需维护少量 C++ Zygisk/LSPlant 胶水层 | **已选定** |
| **方案二：纯 KSU 静态扫描 + 动态 RRO** | 后台脚本扫描 APK 并打包 RRO 挂载到 `/product/overlay` | 不依赖 Zygisk | 新装/更新 App 需重打 RRO 并重启；跨 ROM 签名/挂载脆 | 放弃 |
| **方案三：LSPosed 模块** | Xposed API Hook 桌面或 Framework | 纯 Kotlin 开发简单 | 强依赖 LSPosed 与手动勾选作用域；多一层常驻框架与风控面 | 放弃 |

---

## 3. 系统架构设计

```text
┌──────────────────────────────────────────────────────────────────────┐
│ KernelSU Manager (WebUI 仅打开时临时运行，关闭即销毁)                  │
│   webroot/{index.html, app.js, style.css}                            │
│     └── ksu.exec() ──▶ 读写 /data/adb/ksu_adaptive_icon/             │
│                        ├── config.json   (全局开关 + 按包名覆盖配置)  │
│                        ├── scope.txt     (自动发现的桌面 + 系统进程)  │
│                        └── detected.json (实时诊断记录：分类/指标/原因)│
└──────────────────────────────────┬───────────────────────────────────┘
                                   │ Root 文件系统 (SELinux 隔离区)
┌──────────────────────────────────▼───────────────────────────────────┐
│ Zygisk Root Companion (按需响应 Unix Socket，无常驻轮询)              │
│   • 校验进程是否在 scope.txt 中                                       │
│   • 向目标进程下发 hook.dex 字节流与 config.json                      │
│   • 接收目标进程异步上报的诊断记录并合并写入 detected.json            │
└──────────────────────────────────┬───────────────────────────────────┘
                                   │ Unix Socket (connectCompanion)
┌──────────────────────────────────▼───────────────────────────────────┐
│ 目标进程 (全机仅 3~4 个：所有 HOME 桌面 + SystemUI + Settings)        │
│   1. libzygisk_iconfix.so (preAppSpecialize / postAppSpecialize)     │
│      • 非目标进程 ──▶ 立即 DLCLOSE_MODULE_LIBRARY (零驻留)            │
│      • 目标进程   ──▶ 初始化 LSPlant + InMemoryDexClassLoader 加载 DEX│
│   2. HookEntry (Kotlin DEX)                                          │
│      • Hook LauncherActivityInfo.getIcon(int density)                │
│      • Hook PackageItemInfo.loadUnbadgedIcon(PackageManager pm)      │
│      • ThreadLocal 防重入 + 按 (pkg, resId, configVersion) 缓存       │
│      • 调用 IconAnalyzer & IconReconstructor 生成 AdaptiveIconDrawable│
└──────────────────────────────────────────────────────────────────────┘
```

### 3.1 动态精准作用域（`service.sh` + Companion）
- 开机完成后由 `service.sh` 查询所有声明 `android.intent.category.HOME` 的桌面包名：
  `cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME`
- 合并内置基础目标：`com.android.systemui`、`com.android.settings`、`com.google.android.apps.nexuslauncher`、`com.android.launcher3`，以及 `config.json` 中用户手动追加的目标进程，去重写入 `/data/adb/ksu_adaptive_icon/scope.txt`。
- WebUI 中“刷新作用域 / 刷新图标缓存”按钮也会重新执行一次桌面发现，确保用户新装第三方桌面后立即纳入覆盖范围。

### 3.2 Hook 切入点与防重入
在目标进程中通过 LSPlant Hook 两个公开、不混淆的 AOSP Framework 方法：
1. `android.content.pm.LauncherActivityInfo.getIcon(int density)`
   - 覆盖 Pixel Launcher、Launcher3、Lawnchair、Nova 等几乎所有桌面应用的主图标加载路径。
2. `android.content.pm.PackageItemInfo.loadUnbadgedIcon(PackageManager pm)`
   - 覆盖 SystemUI（最近任务、分享面板）、Settings（应用管理、电池/存储列表）及部分桌面回退路径。

**防重入与性能保护**：
- 使用 `ThreadLocal<Boolean>` 防止 `LauncherActivityInfo.getIcon` 内部回退调用 `PackageItemInfo.loadUnbadgedIcon` 时重复处理同一图标。
- 跳过系统自身无包名或 `packageName == null` 的调用，以及 `Drawable` 为空或宽高异常（`< 16px`）的图标。
- 在进程内维护轻量 `LruCache<String, Drawable.ConstantState>`（按 `pkg + resId + density + configHash` 缓存），同一图标只分析/重绘一次。

### 3.3 Android 17 / 16KB 页对齐与兼容性
- C++ 层使用支持 Android 12–17（API 31–37）的最新 **LSPlant**（带 Android 16/17 ART 符号适配与 16KB ELF 对齐 `-Wl,-z,max-page-size=16384`）。
- 仅编译 `arm64-v8a`（现代 Android 12+ 设备标配，后续可扩展 `armeabi-v7a`）。
- 若 `LSPlant::Init` 或 Hook 任意步骤失败，记录清晰日志到 `logcat`（tag `KsuIconFix`）并安全降级返回原图标，**绝不导致桌面或 SystemUI 崩溃**。

---

## 4. 双策略图标识别与修复算法

算法完全写在纯 Kotlin 模块（不强依赖 Android Framework 私有 API），所有核心像素分析与重建逻辑均可在 Mac 本地 JVM 单元测试中直接验证。

### 4.1 统一预处理
1. 检查 `config.json` 是否有该包名的手动覆盖策略：
   - `exclude`：直接返回原图标（记录 `MANUAL_EXCLUDE`）。
   - `force_full_bleed`：跳过自动判定，直接走策略 1。
   - `force_white_plate`：跳过自动判定，直接走策略 2。
2. 将原 `Drawable` 渲染到固定工作画布 `W × W`（默认 `192 × 192`，ARGB_8888）。
3. 像素判定辅助函数：
   - **透明像素**：`alpha <= 12`
   - **纯白/近白像素**：`alpha > 200` 且亮度 `L >= 0.92` 且饱和度 `S <= 0.08`
   - **浅灰描边/投影像素**：`alpha > 12` 且 `L >= 0.78` 且 `S <= 0.08`

### 4.2 自动分类规则

#### 分支 A：原图不是 `AdaptiveIconDrawable`（Legacy Bitmap）
1. 裁掉四周透明像素，得到不透明外接框 `opaqueBox`（宽 `ow`、高 `oh`）。
2. 计算 `opaqueBox` 内的不透明像素填充率 `fillRatio`：
   - 若 `fillRatio < 0.52`：判定为透明异形轮廓图标（如纯线条/钥匙/图标无底板），**跳过（`SKIP_IRREGULAR_LEGACY`）**，避免径向外推拉花。
3. 采样 `opaqueBox` 内缩 8% 的周界像素（避开圆角抗锯齿边）：
   - **白边占比 `< 65%`（边缘主要是彩色/深色）** → 命中 **类型 1：`LEGACY_FULL_BLEED`**（典型：TIM、闲鱼、迅雷、MIUI 相机）。
   - **白边占比 `>= 65%`（原图自身带白底）** → 向内剥离纯白和外圈浅灰描边，求内部有色主体框 `coloredBox`：
     - 若 `coloredBox` 有效（面积 `>= 4%`）→ 命中 **类型 2：`LEGACY_WHITE_PLATE`**（典型：微信输入法、夸克）。
     - 否则 → 跳过。

#### 分支 B：原图已是 `AdaptiveIconDrawable`（排查“假自适应白边套娃”）
1. 将完整的 `AdaptiveIconDrawable` 渲染到 `192 × 192` 画布（完整对应 108dp 画布）。
2. 检查外圈安全区以外的环形边缘（距四边 0%–14% 区域）：
   - 若外圈近白像素占比 `< 90%`：说明背景本身已满幅着色，是正常自适应图标 → **跳过（`SKIP_NORMAL_ADAPTIVE`）**。
3. 若外圈为纯白（`>= 90%`），向内剥离纯白与边缘浅灰描边，找到内部有色主体框 `coloredBox`（相对 108dp 画布比例 `ratio = max(cw, ch) / W`）：
   - **假满底色套娃检测（`FAKE_ADAPTIVE_FULL_BLEED`）**：
     - `coloredBox` 占比落在 `0.48 ~ 0.80`；
     - 宽高比接近正方形（`0.85 ~ 1.18`）；
     - `coloredBox` 内部非白像素填充率 `>= 0.82`，且四条边中段（避开圆角）存在清晰的实心非白直边边界。
     - 命中则走 **策略 1（满底色径向外推）**。
   - **白底偏小/双层描边套娃检测（`FAKE_ADAPTIVE_WHITE_PLATE`）**：
     - 未命中假满底色，但满足以下任一条件：
       1. `coloredBox` 异常偏小（`0.16 <= ratio < 0.44`）；或
       2. 在 `coloredBox` 之外、外圈白边之内检测到明显的浅灰圆角描边环（像素占比达阈值）。
     - 命中则走 **策略 2（白底归一化放大）**。
   - 其余情况（如 Google 地图、Chrome、Gmail，标准白底且前景主体处于 0.45–0.66 正常区间）→ **跳过（`SKIP_NORMAL_WHITE_ADAPTIVE`）**。

### 4.3 重建标准 `AdaptiveIconDrawable`

#### 策略 1：满底色径向外推（`FULL_BLEED`）
1. 裁剪出 `coloredBox`（若原图存在 1–2px 白色抗锯齿残留边，向内微裁 2% 去除白晕）。
2. 将裁剪主体缩放到目标尺寸 `targetSize = round(192 * 0.72 * userScale)`（默认占 108dp 画布的 72%，即刚好贴合 72dp 可见视口，保证内部图案和文字绝不被圆形或圆角遮罩裁切），居中绘制到 `192 × 192` 中间画布。
3. **径向外推填充（Radial Extrapolation）**：
   - 对画布上所有未填充/透明的外围像素 `(x, y)`，沿指向画布中心 `(cx, cy)` 的单位方向步进，取命中的第一个实心（`alpha >= 230`）像素颜色填入 `(x, y)`（为防边缘杂色，向内再深取 2px 采样）。
   - 算法在 `IntArray` 上纯整数/定点数执行，192×192 单图标耗时 `< 2 ms`。
4. 封装返回 `AdaptiveIconDrawable(BitmapDrawable(res, extrapolatedBitmap), null)`。

#### 策略 2：白底去重 + 前景归一化放大（`WHITE_PLATE`）
1. 裁剪出 `coloredBox`（外围纯白及浅灰圆角描边已被剥离）。
2. 背景层使用纯白 `ColorDrawable(Color.WHITE)` 铺满 108dp 画布。
3. 前景层将 `coloredBox` 按保持纵横比的方式缩放到目标视觉权重 `targetSize = round(192 * 0.56 * userScale)`（约占 108dp 画布的 56%，与 Google 原生白底图标视觉大小一致），居中绘制到透明 `192 × 192` 前景画布。
4. 封装返回 `AdaptiveIconDrawable(ColorDrawable(Color.WHITE), BitmapDrawable(res, foregroundBitmap))`。

---

## 5. 配置结构与 KernelSU WebUI 设计

### 5.1 配置文件 `/data/adb/ksu_adaptive_icon/config.json`
```json
{
  "version": 1,
  "enabled": true,
  "enableFullBleed": true,
  "enableWhitePlate": true,
  "enableFakeAdaptiveFix": true,
  "defaultFullBleedScale": 1.0,
  "defaultWhitePlateScale": 1.0,
  "extraScopes": [],
  "overrides": {
    "com.example.app": {
      "mode": "auto | exclude | force_full_bleed | force_white_plate",
      "scale": 1.05
    }
  }
}
```

### 5.2 诊断文件 `/data/adb/ksu_adaptive_icon/detected.json`
由 Root Companion 聚合写入，记录 Hook 实际处理过的每一个包名：
```json
{
  "updatedAt": 1796540000,
  "apps": {
    "com.tencent.tim": {
      "packageName": "com.tencent.tim",
      "label": "TIM",
      "sourceProcess": "com.google.android.apps.nexuslauncher",
      "originalType": "BitmapDrawable",
      "classification": "LEGACY_FULL_BLEED",
      "action": "FULL_BLEED",
      "fillRatio": 0.94,
      "contentRatio": 0.88,
      "whiteBorderRatio": 0.04,
      "reason": "非自适应位图，边缘为实心彩底"
    }
  }
}
```

### 5.3 WebUI 功能（`webroot/`，纯静态 HTML/CSS/JS，零常驻）
1. **顶部状态栏**：模块启用总开关、当前作用域进程数、一键**“保存并刷新图标缓存”**按钮（保存 `config.json` → 刷新 `scope.txt` → 清理常见桌面图标缓存 DB 并重启当前桌面，无需重启手机即可看到变化）。
2. **全局策略开关**：满底外推开关、白底放大开关、假自适应检测开关、全局默认缩放调节。
3. **应用检测与调试列表**：
   - 支持按状态筛选：**全部 / 已修复（满底）/ 已修复（白底）/ 原生放行 / 手动覆盖**，支持包名/应用名搜索。
   - 每行展示应用名、包名、分类标签、诊断指标（`fillRatio`、`contentRatio`、判定原因）。
   - 点开即可切换该 App 的模式（`自动` / `排除` / `强制满底外推` / `强制白底放大`）并拖动缩放滑块（`0.80x ~ 1.30x`）。
4. **作用域与日志面板**：查看当前已自动发现的桌面与系统进程名单、导出/查看最近错误日志，方便测试和排障。

---

## 6. 工程结构与 Mac 本地构建验证流程

```text
ksu-adaptive-icon/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle/wrapper/
├── hook/                         # Kotlin DEX 模块：IconAnalyzer + IconReconstructor + HookEntry + 单元测试
├── native/                       # C++ Zygisk v4 + LSPlant + Companion 模块（arm64-v8a）
├── module/                       # KSU 模块骨架：module.prop, customize.sh, service.sh, webroot/
└── docs/superpowers/specs/       # 设计文档
```

### 构建与验证闭环（全在 Mac 本地完成）
1. **单元测试**：`./gradlew :hook:test` 验证分类器与径向外推/白底归一化算法（覆盖合成样例与真机提取的图标样本）。
2. **一键出包**：`./gradlew packageModuleRelease` 自动编译 `hook.dex` + `arm64-v8a.so` + 打包 `webroot/`，生成 `build/outputs/ksu-adaptive-icon-v0.1.0.zip`。
3. **真机闭环**：Mac USB `adb push` 推包 → `adb shell su -c "ksud module install ..."` 安装 → 重启后通过 `adb` 读取 `detected.json`、检查 `logcat -s KsuIconFix`、并用 `adb exec-out screencap` 截屏核对 TIM、闲鱼、微信输入法、夸克、迅雷、MIUI 相机等图标的真实视觉效果。
