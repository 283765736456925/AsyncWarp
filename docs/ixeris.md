# Ixeris 窗口响应回归测试

适用环境为 Windows x64、Minecraft 1.21.1、NeoForge 21.1.268 和 Ixeris 4.7.1。开启 AsyncWarp、6DoF 和手部与 HUD 分层，保留 Ixeris 的独立事件线程。

1. 在测试副本中正常启动游戏。确认日志出现 `Ixeris Event Polling Thread`，且主菜单可以操作。此时不应出现 `Created click-through Vulkan child`。
2. 进入单人世界，切换至第一人称并关闭菜单。确认此时才创建 Vulkan 子窗口。首次加载会编译着色器。
3. 持续转动视角，至少观察 10 秒。用 Windows 的 `IsHungAppWindow` 分别检查日志中列出的子窗口和父窗口句柄，两者都应返回 0。仅凭 `WarpFPS` 无法判断窗口能否响应消息。
4. 按 F8 关闭并重新开启 AsyncWarp，返回主菜单，再次进入世界。确认两种显示模式均可正常切换，菜单没有残留画面。
5. 退出游戏，确认日志出现 `Shutdown complete`。

自动测试可使用 JVM 参数 `-Dasyncwarp.phase2WorldTest=true` 和游戏参数 `--quickPlaySingleplayer <测试存档目录名>`。保持游戏窗口聚焦，或在副本中设置 `pauseOnLostFocus:false`。检查 `phase2_test` 的分层截图和日志中的 `[WorldTest] PASS`。该模式会自动退出，需另行手动测试菜单切换。
