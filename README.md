# AsyncWarp

面向 **Minecraft 1.21.1 (NeoForge)** 的软件级 **6DoF / 3DoF 异步重投影（Async Frame Warp）+ 对称超视场渲染（Overscan）** 模组。通过同卡 OpenGL → Vulkan 零拷贝互操作（`GL_EXT_memory_object` / `VK_KHR_external_memory_win32`），在 OpenGL 版 Minecraft（含 Sodium + Iris 光影与大型整合包如 ATM10）中实现类似 NVIDIA Reflex 2 Frame Warp 的超低视角延迟与高刷输出。

## 核心特性

- **6DoF / 3DoF 异步重投影**：将「世界渲染」与「视角响应 / 画面上屏」解耦，独立 Vulkan 线程按显示器刷新率或自定义帧率读取最新 Win32 原始鼠标输入（`WM_INPUT`）与相机轨迹，结合深度缓冲实时重投影输出，显著降低低帧率场景下的视角延迟与拖影感。
- **同卡 GL → Vulkan 零拷贝互操作**：直接共享颜色、深度与叠加层显存，支持硬件 Async Compute 独立队列与完成态信箱（Completed-Only Promotion），零阻塞等待 OpenGL 渲染完成。
- **对称超视场渲染（Overscan 0%–50%）**：在世界渲染阶段扩大视场边缘，大幅甩镜时消除黑边与边缘拉伸，静止时中心像素零损。
- **手部与 2D HUD 独立分层**：自动分离第一人称手部与 2D 界面，兼容 **Sodium** 与 **Iris** 光影（含全超视场手部深度掩码提取与防渗色保护），准星、手部与 UI 保持锐利不变形。
- **3 层脱遮挡补洞**：结合历史帧回填（History Backfill）与 7 级深度感知 Push-Pull 金字塔，平滑填补 6DoF 横移产生的脱遮挡空洞。
- **硬件 VBlank 相位对齐与 F3 实时遥测**：内置 Win32 DWM/QPC VBlank 时钟对齐，并在 F3 调试界面提供实时管线甘特图与「视角 / 移动 / 世界 / 等VSync」四维延迟拆解。
- **开箱即用**：成品 JAR 已内置 LWJGL Vulkan、Shaderc 与 Windows x64 原生库，无需额外依赖。

## 运行环境

- **操作系统**：Windows x64（需显卡驱动支持 Vulkan 与 OpenGL-Vulkan 外部显存互操作）
- **Minecraft**：1.21.1
- **模组加载器**：NeoForge 21.1+（已在 NeoForge 21.1.268 / ATM10 环境验证）
- **兼容性**：支持原版、Sodium、Iris 光影（MakeUp-UltraFast、BSL 等）及大型整合包（ATM10）

## 游戏内快捷键

| 按键 | 功能 |
|---|---|
| `F6` | 切换重投影模式（`6DoF` / `3DoF` / `1:1 Passthrough`） |
| `F7` | 切换对称超视场比例（`0%` / `20%` / `30%`（默认） / `40%` / `50%`） |
| `F8` | 总开关（ON / OFF 原版 OpenGL，可在 F3 界面实时对比四维延迟） |
| `F9` | 测试世界限帧（`OFF` / `10` / `20` / `30` FPS，不阻塞 20Hz Tick 与输入） |
| `F10` | 切换重投影输出节拍（`Auto Monitor Hz (MAILBOX)` / `240` / `330` / `1:1 Low-Latency` / `FIFO VSync`） |

> 提示：若在整合包（如 ATM10）中与其它模组默认热键冲突，可在「选项 → 按键绑定」中修改，或直接编辑配置文件。

## 配置文件

配置文件位于 `config/asyncwarp/config.json`，支持 **4Hz 自动热重载**，修改保存后无需重启游戏即可生效。

## 从源码构建

```powershell
# 编译并打包成品 JAR（输出至 build/libs/asyncwarp-0.1.0-alpha.jar）
.\gradlew.bat build

# 运行 GL/Vulkan 零拷贝互操作硬件探针
.\gradlew.bat runInteropProbe

# 启动开发沙盒客户端
.\gradlew.bat runClient
```

## 致谢与参考

- 架构与部分算法思路参考了 [Tythee/Minecraft-Reflex](https://modrinth.com/mod/reflex-antilag)。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
