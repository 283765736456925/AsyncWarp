# 安全策略 / Security Policy

## 支持的版本 / Supported Versions

| 版本 / Version | 是否支持安全更新 / Supported |
| --- | --- |
| `0.1.x` | ✅ 是 / Yes |

## 漏洞反馈 / Reporting a Vulnerability

由于 AsyncWarp 涉及本地 Vulkan / Win32 原生调用与内置 `shaderc.dll` 动态库，如发现任何安全隐患（例如潜在内存越界、本地权限风险、供应链依赖风险等）：

- **优先方式**：请通过本仓库的 GitHub Security Advisories（私有漏洞报告通道）私密提交，避免在修复前公开细节。
- **备选方式**：如无法使用私有报告通道，请在提交 Issue 时仅说明影响范围并联系维护者私下同步复现步骤。

普通的游戏崩溃、渲染画面异常或驱动兼容性问题，请直接使用 [Issues](https://github.com/283765736456925/AsyncWarp/issues) 反馈。
