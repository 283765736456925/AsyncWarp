# 参与贡献 / Contributing to AsyncWarp

欢迎为 **AsyncWarp** 提交 Bug 反馈、光影/整合包兼容性报告以及 Pull Request！

## 开发环境要求

- **OS**：Windows x64（显卡驱动支持 Vulkan 及 GL-Vulkan 外部显存互操作）
- **JDK**：Java 21
- **Minecraft / Loader**：Minecraft 1.21.1 + NeoForge 21.1+

## 本地构建与测试

```powershell
# 编译并打包成品 JAR（输出至 build/libs/asyncwarp-*.jar）
.\gradlew.bat build

# 运行 GL/Vulkan 零拷贝互操作硬件探针
.\gradlew.bat runInteropProbe

# 启动 NeoForge 开发沙盒客户端
.\gradlew.bat runClient
```

> 如需加快国内依赖下载，可附加 `-PuseAliyunMirror=true`，或通过 `-PlocalMavenRepo=<path>` 指定本地 Maven 缓存。

## 提交 PR 规范

1. 从 `master` 分支切出独立特性或修复分支（如 `fix/iris-hand-mask`、`feat/config-ui`）。
2. 保持改动聚焦，避免在同一次 PR 中混入无关格式调整或本机路径配置。
3. 提交前确保 `.\gradlew.bat build` 通过，并在 PR 描述中附上测试环境（GPU 型号、驱动版本、是否开启 Sodium / Iris 光影）。
4. 仓库采用 Squash / Rebase 合并方式，PR 标题将作为默认提交标题，建议使用清晰的英文或中英双语标题。

## 行为准则

请遵守本项目的 [Code of Conduct](CODE_OF_CONDUCT.md)，保持友善、理性与建设性的技术交流。
