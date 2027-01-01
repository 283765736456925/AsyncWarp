# AsyncWarp

[![Release](https://img.shields.io/github/v/release/283765736456925/AsyncWarp?include_prereleases&style=flat-square)](https://github.com/283765736456925/AsyncWarp/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1%20%7C%201.21.1-52a535?style=flat-square)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Forge%2047%2B%20%7C%20NeoForge%2021.1%2B-f16436?style=flat-square)](https://neoforged.net/)
[![Platform](https://img.shields.io/badge/Platform-Windows%20x64-0078d4?style=flat-square)](https://github.com/283765736456925/AsyncWarp/releases)
[![License](https://img.shields.io/github/license/283765736456925/AsyncWarp?style=flat-square)](LICENSE)

面向 **Minecraft 1.21.1 (NeoForge)** 与 **Minecraft 1.20.1 (Forge)** 的软件级 **6DoF / 3DoF 异步重投影（Async Frame Warp）+ 对称超视场渲染（Overscan）** 模组。通过同卡 OpenGL → Vulkan 零拷贝互操作（`GL_EXT_memory_object` / `VK_KHR_external_memory_win32`），在 OpenGL 版 Minecraft（含 Sodium / Embeddium + Iris / Oculus 光影与大型整合包如 ATM10）中实现类似 NVIDIA Reflex 2 Frame Warp 的超低视角延迟与高刷输出。

> **English Summary**: Software-level **6DoF / 3DoF Async Frame Warp + Symmetric Overscan** mod for **Minecraft 1.21.1 (NeoForge 21.1+)** and **Minecraft 1.20.1 (Forge 47+)** on Windows x64. Uses single-GPU OpenGL → Vulkan zero-copy external memory interop, Win32 Raw Input (`WM_INPUT`), independent Vulkan presentation, and depth-aware disocclusion hole filling—compatible with **Sodium / Embeddium**, **Iris / Oculus Shaders**, and heavy modpacks like **ATM10**.

## 核心特性

- **6DoF / 3DoF 异步重投影**：将「世界渲染」与「视角响应 / 画面上屏」解耦，独立 Vulkan 线程按显示器刷新率或自定义帧率读取最新 Win32 原始鼠标输入（`WM_INPUT`）、无锁实时移动按键探针（`MovementInputProbe`）与经碰撞约束的相机轨迹，结合深度缓冲实时重投影输出，显著降低低帧率场景下的视角延迟、拖影与急停/反向过冲。
- **同卡 GL → Vulkan 零拷贝互操作**：直接共享颜色、深度与叠加层显存，支持硬件 Async Compute 独立队列与完成态信箱（Completed-Only Promotion），零阻塞等待 OpenGL 渲染完成。
- **3D 世界超分辨率与独立锐化**：支持 50%–100% 3D 世界渲染分辨率缩放（仅降低 3D 世界渲染负载，第一人称手部、准星与 2D HUD 始终保持原生分辨率），内置 Vulkan 端实时超分算法（`DG-EASU` / `DG-Lanczos` / `Bilinear`）与仅作用于 3D 世界的 AMD RCAS 锐化，支持「仅开启光影时启用缩放」与「原生 100% 锐化」，并针对 Iris 光影手部提取加入了缩放抗锯齿。
- **动态模糊（仅作用于 3D 世界）**：与显示器刷新率无关的相机动态模糊，在高速转头与甩镜时增强高刷顺滑感；手部、准星与 2D HUD 保持锐利，设为关闭或视角静止时完全跳过计算、零额外开销。
- **引导式自动基准测试、光影冲突一键关闭与配置推荐向导**：自动检测当前场景稳定性、原生帧率与显存占用，内置双层 Iris 光影冲突检测（覆盖 TAA、光影动态模糊、屏幕暗角、景深 DoF、镜头光晕、镜头污渍、边缘色差、世界弯曲/镜头畸变 8 类冲突），支持一键关闭、风险二次确认与取消自动回滚；支持实时放大对比原生画质设定画质底线、自动切换开光影/无光影双模式测速，提供「边缘防拉伸优先」与「原生帧均衡」双策略实景对比及动态模糊自动环视预览，测完可一键应用最适合当前硬件的配置。
- **对称超视场渲染（Overscan 0%–50%）**：在世界渲染阶段扩大视场边缘，大幅甩镜时消除黑边与边缘拉伸，静止时中心像素零损；支持分别为开光影与无光影保存独立的超视场比例（`shaderOverscanPercent`），随 Iris 光影开关自动切换。
- **手部与 2D HUD 独立分层**：自动分离第一人称手部与 2D 界面，兼容 **Sodium** 与 **Iris** 光影（含全超视场手部深度掩码提取、缩放抗锯齿与防渗色保护），准星、手部与 UI 保持锐利不变形。
- **3 层脱遮挡补洞与光影轮廓去污染**：结合历史帧回填（History Backfill）与动态全收敛至 1×1（最高 13 级，支持至 8K）的深度感知 Push-Pull 金字塔，平滑填补 6DoF 横移脱遮挡空洞，加入永不纯黑的 3DoF 兜底回退、无奇点 L∞ 视锥边缘投影（修复 >90° 快速甩镜角点塌缩）、16 纹素十字采样深度断层检测，以及针对 Iris 光影 TAA / FXAA / Bloom 边缘渗色、方块残影与天空溢色的联合轮廓去污染。
- **独立遥测面板与硬件 VBlank 相位对齐**：内置 Win32 DWM/QPC VBlank 时钟对齐，并提供原版风格的独立遥测面板（在设置菜单中手动开关，不随 F3 打开，避免遮挡调试信息），实时展示管线甘特图与「视角 / 移动 / 世界 / 等待 VSync」四维延迟拆解。
- **开箱即用**：成品 JAR 已内置 LWJGL Vulkan、Shaderc 与 Windows x64 原生库（`shaderc.dll`），无需额外依赖。

## 运行环境

- **操作系统**：Windows x64（显卡驱动需支持 Vulkan 与 OpenGL-Vulkan 外部显存互操作）
- **Minecraft & 加载器**：
  - `1.21.1` — NeoForge `21.1+`（Java 21，已在 NeoForge `21.1.268` / ATM10 环境验证）
  - `1.20.1` — Forge `47+`（Java 17，已在 Forge `47.4.0` 环境验证）
- **兼容性**：支持原版、Sodium / Embeddium、Iris / Oculus 光影（MakeUp-UltraFast、BSL 等）及大型整合包（ATM10）

## 安装方式

1. 前往 [Releases](https://github.com/283765736456925/AsyncWarp/releases) 页面，按你的游戏版本与加载器下载对应的 JAR：
   - Minecraft 1.21.1 (NeoForge)：`asyncwarp-*-mc1.21.1-neoforge.jar`（或 `asyncwarp-*+mc1.21.1-neoforge.jar`）
   - Minecraft 1.20.1 (Forge)：`asyncwarp-*+mc1.20.1-forge.jar`
2. 将 JAR 文件放入实例的 `mods/` 目录并启动游戏即可。
3. 首次启动会自动生成配置文件 `config/asyncwarp/config.json`。

## 游戏内设置菜单与快捷键

AsyncWarp 将原 `F6`–`F10` 五个快捷键合并为**单一快捷键**管理（减少大型整合包按键冲突，可在「选项 → 按键绑定」中修改），也可通过「模组 → AsyncWarp → 配置」直接进入：

| 入口 | 默认 | 说明 |
|---|---|---|
| 打开 AsyncWarp 设置 | `F8` | 呼出 / 关闭原版风格设置菜单（含基础与高级设置页，高级设置带防误触二次确认，内置基准测试向导、「打开配置文件夹」与「恢复默认」按钮） |

> 菜单在宽屏游戏内自动左侧停靠且无背景模糊，调整参数时可实时预览画面效果；悬停任意选项即可查看调高/调低或开关的利弊说明。

## 配置文件

配置文件位于 `config/asyncwarp/config.json`，支持 **4Hz 自动热重载**，修改保存后无需重启游戏即可生效。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 模组总开关 |
| `reprojectionMode` | `"DOF_6"` | 重投影模式：`DOF_6` / `DOF_3` / `OFF_PASSTHROUGH` |
| `overscanPercent` | `30` | 对称超视场比例（`0`–`50`） |
| `shaderOverscanPercent` | `-1` | 开光影时独立对称超视场比例（`-1` 跟随 `overscanPercent`，`0`–`50` 独立覆盖并随 Iris 光影自动切换） |
| `worldRenderScalePercent` | `100` | 3D 世界渲染分辨率缩放（`50`–`100`） |
| `applyScaleOnlyWithShaders` | `false` | 仅在启用 Iris 光影时应用渲染缩放 |
| `upscaleMode` | `"DG_EASU"` | Vulkan 超分算法：`DG_EASU` / `DG_LANCZOS` / `BILINEAR` |
| `upscaleSharpness` | `0.60` | 仅作用于 3D 世界的 AMD RCAS 锐化强度（`0.0`–`1.0`） |
| `sharpenAtNative` | `false` | 原生 100% 分辨率下也启用 RCAS 锐化 |
| `motionBlurStrength` | `0.0` | 仅作用于 3D 世界的相机动态模糊强度（`0.0` 关闭–`1.0`） |
| `separateHandHud` | `true` | 第一人称手部与 2D HUD 独立分层 |
| `historyBackfill` | `true` | 第 2 层历史帧脱遮挡回填 |
| `pushPullHoleFill` | `true` | 第 3 层深度感知 Push-Pull 金字塔补洞 |
| `targetWarpFps` | `0` | 输出节拍：`0` 自动匹配显示器刷新率（MAILBOX）、`-2` 1:1 低延迟、`-1` FIFO VSync、`1..1000` 自定义帧率 |
| `lateLatchLeadMs` | `0.0` | 严格 VSync（FIFO）模式下的提前采样偏移（`0.0`–`5.0` ms） |
| `worldPreWarpAlign` | `true` | 轻载场景平滑对齐刷新率上限与 Vulkan 提交窗口避让 |
| `artificialWorldFpsCap` | `0` | 测试用世界限帧（`0` 关闭，支持 `0`–`240`） |
| `showTelemetryHud` | `false` | 独立显示右下角原版风格四维延迟与甘特图面板（不随 F3 打开） |
| `shaderHotReload` | `true` | 自动监听本地计算着色器修改并热重载 |

## 从源码构建

本项目使用 **Stonecutter** 管理多版本构建，需要 **JDK 21**（1.20.1 目标由 Gradle Toolchain 自动使用 JDK 17）：

```powershell
# 编译并打包所有版本 JAR（输出至 versions/<target>/build/libs/）
.\gradlew.bat buildAll

# 仅构建单个目标版本
.\gradlew.bat :1.21.1-neoforge:build
.\gradlew.bat :1.20.1-forge:build

# 运行 GL/Vulkan 零拷贝互操作硬件探针
.\gradlew.bat :1.21.1-neoforge:runInteropProbe

# 启动当前激活版本的开发沙盒客户端
.\gradlew.bat runActiveClient
```

> 可选参数：国内网络可附加 `-PuseAliyunMirror=true` 加速依赖拉取，或通过 `-PlocalMavenRepo=<path>` 指定本地 Maven 缓存目录。

## 反馈与贡献

如遇到显卡驱动、光影或整合包兼容性问题，欢迎通过 [Issues](https://github.com/283765736456925/AsyncWarp/issues) 提交反馈，并附上显卡型号、驱动版本、NeoForge / 光影版本以及 `latest.log`。

## 致谢与参考

- 架构与部分算法思路参考了 [Tythee/Minecraft-Reflex](https://modrinth.com/mod/reflex-antilag)。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
