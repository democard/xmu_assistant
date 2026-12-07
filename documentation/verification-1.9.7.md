# 1.9.7 发布验证记录

验证日期：2026-12-07。Android **1.9.7 / versionCode 55**，包名 `com.xmu.assistant`，minSdk 26 / targetSdk 35。

[发布说明](releases/v1.9.7.md) · [项目首页](../README.md)

## 自动化与构建

| 检查 | 结果 |
| --- | --- |
| Android 单元与 Robolectric 测试 | `:app:testDebugUnitTest`：901 项通过，0 失败、0 错误、0 跳过 |
| 相机 JavaScript | `node --test android/app/src/test/js/tronclass-camera-enhancement.test.cjs`：40 项通过 |
| Android Lint | `:app:lintDebug`：0 错误、42 警告、14 信息提示 |
| Release 构建 | `:app:assembleRelease`：成功 |
| APK 签名 | APK v2 验证通过，沿用原签名 |
| 相机资源 | APK 内脚本与当前源码一致 |
| 提交格式 | `git diff --check`：通过 |

考试缓存修复前先复现 4 项回归失败，修复后通过；另覆盖切走学期后空结果回写、晚到的启动缓存与新内存数据竞争。相机回归覆盖镜头选择、首次授权、路由取消清理、旧式入口以及硬件缩放失败后的实际倍率反馈。

## 模拟器覆盖升级与启动

Android 35 模拟器从 **1.9.5 / versionCode 53** 覆盖安装到 **1.9.7 / versionCode 55** 成功。安装后的包标记不含 `DEBUGGABLE`；冷启动 `MainActivity` 返回成功，耗时 **423 ms**，进程与前台窗口正常，崩溃日志为空。

已查看启动截图：未登录首页标题、账号输入框、登录按钮与底部五项导航显示正常，没有文字重叠或横向裁切。测试后已关闭模拟器。

## 发布文件与验证范围

发布 APK 为复核交付的同一安装包，大小 **4,105,525 字节**。SHA-256 见仓库 [release/SHA256SUMS.txt](../release/SHA256SUMS.txt)，对应 GitHub Release 中的 `xmu-assistant-release.apk`。

此前在一加 13 真机定位到移动扫码页来源及后摄选择差异：原生扫码使用 0 号主摄，WebView 默认后摄落到近摄受限的 4 号长焦。最终版本的自动化安装验收使用模拟器，未执行真实账号登录、校园签到或完整的登录后业务流程。镜头标识与硬件变焦能力会随设备及 WebView 版本变化。

本次发布范围为 Android 源码、测试、文档与 APK；Windows 历史改动仍在本地，不纳入 v1.9.7。
