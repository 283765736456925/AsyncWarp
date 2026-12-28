# AsyncWarp

[![Release](https://img.shields.io/github/v/release/283765736456925/AsyncWarp?include_prereleases&style=flat-square)](https://github.com/283765736456925/AsyncWarp/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-52a535?style=flat-square)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/NeoForge-21.1%2B-f16436?style=flat-square)](https://neoforged.net/)
[![Platform](https://img.shields.io/badge/Platform-Windows%20x64-0078d4?style=flat-square)](https://github.com/283765736456925/AsyncWarp/releases)
[![License](https://img.shields.io/github/license/283765736456925/AsyncWarp?style=flat-square)](LICENSE)

面向 **Minecraft 1.21.1 (NeoForge)** 的软件级 **6DoF / 3DoF 异步重投影（Async Frame Warp）+ 对称超视场渲染（Overscan）** 模组。通过同卡 OpenGL → Vulkan 零拷贝互操作（`GL_EXT_memory_object` / `VK_KHR_external_memory_win32`），在 OpenGL 版 Minecraft（含 Sodium + Iris 光影与大型整合包如 ATM10）中实现类似 NVIDIA Reflex 2 Frame Warp 的超低视角延迟与高刷输出。

> **English Summary**: Software-level **6DoF / 3DoF Async Frame Warp + Symmetric Overscan** mod for **Minecraft 1.21.1 (NeoForge 21.1+)** on Windows x64. Uses single-GPU OpenGL → Vulkan zero-copy external memory interop, Win32 Raw Input (`WM_INPUT`), independent Vulkan presentation, and depth-aware disocclusion hole filling—compatible with **Sodium**, **Iris Shaders**, and heavy modpacks like **ATM10**.

## 核心特性

- **6DoF / 3DoF 异步重投影**：将「世界渲染」与「视角响应 / 画面上屏」解耦，独立 Vulkan 线程按显示器刷新率或自定义帧率读取最新 Win32 原始鼠标输入（`WM_INPUT`）与相机轨迹，结合深度缓冲实时重投影输出，显著降低低帧率场景下的视角延迟与拖影感。
- **同卡 GL → Vulkan 零拷贝互操作**：直接共享颜色、深度与叠加层显存，支持硬件 Async Compute 独立队列与完成态信箱（Completed-Only Promotion），零阻塞等待 OpenGL 渲染完成。
- **对称超视场渲染（Overscan 0%–50%）**：在世界渲染阶段扩大视场边缘，大幅甩镜时消除黑边与边缘拉伸，静止时中心像素零损。
- **手部与 2D HUD 独立分层**：自动分离第一人称手部与 2D 界面，兼容 **Sodium** 与 **Iris** 光影（含全超视场手部深度掩码提取与防渗色保护），准星、手部与 UI 保持锐利不变形。
- **3 层脱遮挡补洞**：结合历史帧回填（History Backfill）与 7 级深度感知 Push-Pull 金字塔，平滑填补 6DoF 横移产生的脱遮挡空洞。
- **硬件 VBlank 相位对齐与 F3 实时遥测**：内置 Win32 DWM/QPC VBlank 时钟对齐，并在 F3 调试界面提供实时管线甘特图与「视角 / 移动 / 世界 / 等VSync」四维延迟拆解。
- **开箱即用**：成品 JAR 已内置 LWJGL Vulkan、Shaderc 与 Windows x64 原生库（`shaderc.dll`），无需额外依赖。

## 运行环境

- **操作系统**：Windows x64（显卡驱动需支持 Vulkan 与 OpenGL-Vulkan 外部显存互操作）
- **Minecraft**：`1.21.1`
- **模组加载器**：NeoForge `21.1+`（已在 NeoForge `21.1.268` / ATM10 环境验证）
- **兼容性**：支持原版、Sodium、Iris 光影（MakeUp-UltraFast、BSL 等）及大型整合包（ATM10）

## 安装方式

1. 前往 [Releases](https://github.com/283765736456925/AsyncWarp/releases) 页面下载最新 `asyncwarp-*.jar`。
2. 将 JAR 文件放入 Minecraft 1.21.1 NeoForge 实例的 `mods/` 目录并启动游戏即可。
3. 首次启动会自动生成配置文件 `config/asyncwarp/config.json`。

## 游戏内快捷键

| 按键 | 功能 |
|---|---|
| `F6` | 切换重投影模式（`6DoF` / `3DoF` / `1:1 Passthrough`） |
| `F7` | 切换对称超视场比例（`0%` / `20%` / `30%`（默认） / `40%` / `50%`） |
| `F8` | 总开关（ON / OFF 原版 OpenGL，可在 F3 界面实时对比四维延迟） |
| `F9` | 测试世界限帧（`OFF` / `10` / `20` / `30` FPS，不阻塞 20Hz Tick 与输入） |
| `F10` | 切换重投影输出节拍（`Auto Monitor Hz (MAILBOX)` / `240` / `330` / `1:1 Low-Latency` / `FIFO VSync`） |

> 提示：在大型整合包（如 ATM10）中，`F7` / `F9` 可能与 MoreOverlays、FramedBlocks 等模组默认按键冲突，可在「选项 → 按键绑定」中修改，或直接热编辑配置文件。

## 配置文件

配置文件位于 `config/asyncwarp/config.json`，支持 **4Hz 自动热重载**，修改保存后无需重启游戏即可生效。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 模组总开关（对应 `F8`） |
| `reprojectionMode` | `"DOF_6"` | 重投影模式：`DOF_6` / `DOF_3` / `OFF_PASSTHROUGH` |
| `overscanPercent` | `30` | 对称超视场比例（`0`–`50`） |
| `separateHandHud` | `true` | 第一人称手部与 2D HUD 独立分层 |
| `historyBackfill` | `true` | 第 2 层历史帧脱遮挡回填 |
| `pushPullHoleFill` | `true` | 第 3 层深度感知 Push-Pull 金字塔补洞 |
| `targetWarpFps` | `0` | 输出节拍：`0` 自动匹配显示器刷新率（MAILBOX）、`-2` 1:1 低延迟、`-1` FIFO VSync、`1..1000` 自定义帧率 |
| `worldPreWarpAlign` | `true` | 轻载场景平滑对齐刷新率上限与 Vulkan 提交窗口避让 |
| `artificialWorldFpsCap` | `0` | 测试用世界限帧（`0` 关闭，支持 `0`–`240`） |
| `showF3Gantt` | `true` | 在 F3 调试界面显示四维延迟与管线甘特卡片 |
| `shaderHotReload` | `true` | 自动监听本地计算着色器修改并热重载 |

## 从源码构建

需要 **JDK 21**：

```powershell
# 编译并打包成品 JAR（输出至 build/libs/asyncwarp-0.1.0-alpha.jar）
.\gradlew.bat build

# 运行 GL/Vulkan 零拷贝互操作硬件探针
.\gradlew.bat runInteropProbe

# 启动开发沙盒客户端
.\gradlew.bat runClient
```

> 可选参数：国内网络可附加 `-PuseAliyunMirror=true` 加速依赖拉取，或通过 `-PlocalMavenRepo=<path>` 指定本地 Maven 缓存目录。

## 反馈与贡献

如遇到显卡驱动、光影或整合包兼容性问题，欢迎通过 [Issues](https://github.com/283765736456925/AsyncWarp/issues) 提交反馈，并附上显卡型号、驱动版本、NeoForge / 光影版本以及 `latest.log`。

## 致谢与参考

- 架构与部分算法思路参考了 [Tythee/Minecraft-Reflex](https://modrinth.com/mod/reflex-antilag)。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
