# KSU Adaptive Icon Fix

一款基于 **KernelSU + Zygisk + LSPlant** 的自适应图标修复模块（**无需 LSPosed**，无后台常驻进程），用于自动解决国产应用在 Pixel Launcher 及各类第三方启动器中出现的「彩底套白边」「白底套双层白圈 / 图标过小」等问题。

---

## 核心特性

- **无 LSPosed · 零常驻功耗**
  - 通过 Zygisk + LSPlant 直接 Hook AOSP 公共 Framework 图标加载接口，仅在桌面 / SystemUI / 设置首次加载构建图标缓存时运行；非作用域应用在 `preAppSpecialize` 即自动卸载，无常驻服务。
- **双策略智能识别 & 高清重建**
  - **方形彩底去白边**：识别老式非自适应彩底与假自适应套白框图标，按 72dp/108dp 规范在 `432×432 (xxxhdpi)` 分辨率下重建，2K 高分屏下依旧锐利。
  - **白底偏小图标放大**：自动去除内嵌灰边与双层白圈，将主体归一化至原生自适应图标视觉比例。
  - **防误伤保护**：自动跳过正常原生自适应图标与不规则透明旧图标。
- **自适应纯色 / 渐变底色覆盖**
  - 对纯色或线性渐变底色图标（如学习通、闲鱼、TIM 等）自动剔除贴边前景并拟合 2D 渐变底色场；缩小倍率时外圈无缝延续原底色不拉丝，复杂多色拼接图自动回退径向外推。
- **内置 KernelSU WebUI**
  - 策略总开关、各项功能开关、全局默认缩放（`0.65x ~ 1.30x`）。
  - 应用「修改组 / 不修改组」分栏管理，支持实时渐变底色预览、非线性震动步进微调、点击数值直接键入倍率。
  - 一键安全清理桌面图标缓存并重启桌面（**不触碰桌面排版与文件夹数据库**）。
- **在线检测更新**
  - 标准 `updateJson` 配置，在 KernelSU / Magisk 管理器内即可一键检测并升级到最新 Release。

---

## 运行环境要求

- **架构**：`arm64-v8a`（已支持 16KB Page Size 对齐）
- **系统**：Android 12 – Android 17（API 31 – 37）
- **Root 与框架**：KernelSU / KernelSU Next / Magisk + **Zygisk**（如 Zygisk Next / ReZygisk）

---

## 安装与使用

1. 前往 [Releases](https://github.com/CyberWei922/ksu-adaptive-icon/releases) 下载最新 `ksu-adaptive-icon-v*.zip`。
2. 在 KernelSU 管理器中刷入模块并**重启手机**（首次安装会自动清理旧图标缓存）。
3. 如需微调个别应用图标大小或移入/移出修改组：
   - 在 KernelSU 管理器模块列表中点击本模块的 **「打开（WebUI）」** 按钮。
   - 调整完成后点击 **「保存配置 · 清理缓存并重启桌面」** 即可生效。
4. 后续版本发布后，直接在 KernelSU 管理器内点击 **「更新」** 即可自动拉取新版。

---

## 从源码构建

### 依赖环境
- JDK 17+
- Android SDK Platform 35 & Build-Tools `35.0.0`
- Android NDK `28.2.13676358` (r28c)
- CMake `>= 3.28` + Ninja + Python 3 + `zip`

### 构建命令

```bash
# 1. 拉取并自动修补 LSPlant / Dobby / libcxx 依赖
./scripts/setup-deps.sh

# 2. 运行全部单元测试并打包 KernelSU 模块 ZIP
./build.sh
```

构建产物位于 `dist/ksu-adaptive-icon-<version>.zip` 及其 `.sha256` 校验文件。

---

## 发版与自动更新流程（维护者）

1. 更新 `module/module.prop` 中的 `version` 与 `versionCode`（递增整数），并在 `CHANGELOG.md` 顶部补充新版更新日志。
2. 提交并推送对应 tag（例如 `git tag v1.1.0 && git push origin main v1.1.0`）。
3. GitHub Actions（`.github/workflows/release.yml`）会自动完成单元测试、NDK 编译、打包上传 GitHub Release，并自动更新 `main` 分支的 `update.json`。

---

## 致谢

- [KernelSU](https://github.com/tiann/KernelSU) & [Zygisk API](https://github.com/Dr-TSNG/ZygiskNext)
- [LSPlant](https://github.com/LSPosed/LSPlant)
- [Dobby](https://github.com/jmpews/Dobby)
- [xDL](https://github.com/hexhacking/xDL)

## 开源协议

本项目采用 [GNU General Public License v3.0](LICENSE) 开源。
