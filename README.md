# 来电自动接听（LSPosed）

一个面向 LineageOS 24.0 系统电话应用的 LSPosed 模块。模块在电话设置中加入“自动接听”开关，并在符合条件的来电进入响铃状态时调用 Dialer 自身的接听接口。

本项目不是独立拨号器，也不替换系统电话应用；它通过 LSPosed 在现有的 `com.android.dialer` 进程中扩展设置和来电处理逻辑。

## 功能

- 在系统电话应用的“设置”页面增加“自动接听”开关。
- 开关默认关闭，状态保存在电话应用进程可访问的本地私有偏好中。
- 开启后，只处理**来电方向为 incoming 且当前状态为 ringing** 的电话。
- 通过 Android Telecom 的 `Call.answer(videoState)` 接口接听，沿用当前来电的视频状态；不模拟点击接听按钮。
- 不处理拨出电话，也不对非响铃状态的电话执行自动接听。
- 长按通话记录的号码信息区域，会在系统原有上下文菜单中增加一个**编辑显示号码**入口。
- 只有点击该菜单项才打开编辑窗口；保存后立即刷新当前记录，恢复原号码也在编辑窗口内完成。
- 自定义号码和归属地按通话记录 ID 保存到本地缓存；后续进入通话记录直接从缓存恢复显示，不重复查询数据库。
- 真实通话记录号码、拨号、复制、短信、拦截和举报操作均保持原样，界面会标记“已修改显示”。

## 工作方式

模块由 LSPosed 加载，目标包名为 `com.android.dialer`。

主要 Hook 点：

| 用途 | 目标 |
| --- | --- |
| 注入设置开关 | `com.android.dialer.app.settings.DialerSettingsActivity$PrefsFragment` 的 `onCreatePreferences(Bundle, String)` |
| 同步开关显示状态 | `androidx.preference.SwitchPreferenceCompat` 的视图绑定过程 |
| 处理来电 | 独立入口 `CallAutoAnswerHook`：`com.android.incallui.InCallServiceImpl.onCallAdded(Call)` |
| 编辑通话记录显示号码 | 独立入口 `CallLogDisplayNumberModule`：仅在通话记录菜单触发编辑；保存过覆盖值后，通话记录页可见时才恢复显示 |

来电回调执行原始 Dialer 逻辑后，模块检查开关状态、电话状态和来电方向；全部符合条件时调用 `Call.answer(details.getVideoState())`。

自动接听开关使用独立偏好文件 `call_auto_answer`，键名为 `enabled`。通话记录编辑使用另一独立入口、独立偏好文件 `call_log_display_number_overrides` 和独立数据缓存；两者不共享开关、数据或初始化代码。数据通过目标电话应用的 `Context` 读写，不依赖 LSPosed Remote Preferences，也不需要独立模块服务。

### 修改通话记录显示号码

1. 在通话记录列表中长按号码信息区域。
2. 在系统上下文菜单中点击“修改显示号码”。
3. 编辑框只接受连续的 11 位数字，例如 `13800138000`；不允许输入空格、短横线或其他符号。
4. 保存后列表按 Dialer 的 3-4-4 样式显示，例如 `138 0013 8000`，保留两个分组空格。当前行立即更新，不等待异步列表刷新。
5. 归属地继续由 Dialer 原有的号码处理流程生成，模块不另建号段库、不自行查询或覆盖归属地。再次进入通话记录时，从本地号码缓存恢复显示；编辑窗口内可恢复原号码。

自定义号码只替换通话记录列表的显示号码。Android 通话记录数据库中的真实号码，以及拨号、复制、短信、拦截和举报操作均保持不变。Dialer 处理该显示号码时，原始号码只在内存对象中临时替换，并在本次加载结束后立即恢复。

## 后台行为

模块没有自己的常驻 Service、Receiver、Job、Alarm 或电话状态轮询任务。自动接听入口只响应设置页和真实来电回调。通话记录入口只在用户打开记录菜单时增加“修改显示号码”；只有点击该菜单项才打开编辑器。没有自定义号码时，通话记录页只检查一个布尔缓存标记然后立即返回；存在自定义号码时，页面可见后从本地缓存恢复号码映射，列表行只读取映射并覆盖号码显示。号码的归属地继续由 Dialer 原有流程处理，不加载额外号段库。保存时直接更新当前行的 TextView，再异步写入本地缓存。

## 兼容性

| 项目 | 要求 |
| --- | --- |
| 系统 | LineageOS 24.0 / Android 17（API 37） |
| 目标应用 | LineageOS 系统电话应用，包名 `com.android.dialer` |
| Hook 框架 | LSPosed，Modern API |
| API 元数据 | 最低 API 101，目标 API 102 |
| ABI | 由 Android Gradle Plugin 按设备构建配置生成 |

模块依赖 LineageOS 24.0 Dialer 中的类名和方法签名。其他 ROM、第三方拨号器或修改过实现的 Dialer 不保证兼容，即使它们使用相同的包名也不代表 Hook 点一致。

## 安装与启用

1. 安装构建得到的 `Call-AutoAnswer-LSPosed.apk`。
2. 在 LSPosed 管理器的模块列表中启用“来电自动接听”。
3. 确认作用域只包含系统电话应用（`com.android.dialer`）。
4. 按 LSPosed 的提示重启目标应用或重启系统，使模块在新的 Dialer 进程中加载。
5. 打开系统电话应用 → 设置 → 自动接听，将开关打开。

开关关闭时不会自动接听。需要停止模块时，可在 LSPosed 中停用模块；卸载前也应先停用。

## 构建

### 环境

- JDK 21
- Android SDK Platform 37
- Android Build Tools 37.0.0
- Gradle 9.9.4
- Android Gradle Plugin 9.2.1

项目使用 libxposed Modern API 102（编译依赖）。

### 本地调试构建

在仓库根目录执行：

```sh
cd call-auto-answer-module
gradle :app:assembleDebug --no-daemon
```

Debug APK 输出位置：

```
app/build/outputs/apk/debug/app-debug.apk
```

Release 构建配置了独立签名。正式 Release APK 由仓库中的 GitHub Actions 工作流构建，并使用仓库 Actions Secrets 中配置的签名密钥；不要将签名密钥或密码提交到仓库。

## 自动构建

工作流：`.github/workflows/build-call-auto-answer-module.yml`

当 `call-auto-answer-module/` 下的项目文件或该工作流发生变更时，会在 `call-auto-answer-module` 分支自动运行；也可以在 GitHub Actions 页面手动触发。

工作流会：

1. 配置 JDK 21、Gradle 9.9.4 和 Android SDK 37。
2. 使用 Release 签名配置构建 APK。
3. 验证 APK 签名、包名、版本信息及 LSPosed 模块元数据。
4. 生成 `SHA256SUMS.txt`，并将 APK 与校验文件上传为 `Call-AutoAnswer-LSPosed` Artifact。

Artifact 默认保留 14 天。下载后可使用校验文件核对 APK 完整性。

## 项目结构

```
.
├── .github/
│   └── workflows/
│       └── build-call-auto-answer-module.yml
└── call-auto-answer-module/
    ├── app/
    │   └── src/main/
    │       ├── AndroidManifest.xml
    │       ├── java/dev/shell/callautoanswer/hook/
    │       │   └── CallAutoAnswerHook.java
    │       ├── res/
    │       └── resources/META-INF/xposed/
    ├── build.gradle.kts
    ├── gradle.properties
    └── settings.gradle.kts
```

## 问题反馈

反馈问题时请注明系统版本、Dialer 来源/版本、LSPosed 版本、模块构建编号，以及问题发生时自动接听开关是否开启。请勿在公开 Issue 或日志中附带电话号码、联系人、通话内容等隐私信息。

## 许可证与使用限制

本项目中由维护者编写的代码和文档采用 **PolyForm Noncommercial License 1.0.0**，完整条款见仓库根目录的 [LICENSE](LICENSE)，官方文本见 [PolyForm Noncommercial 1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0)。

- 允许个人以非商业目的免费使用、学习、研究、测试和修改。
- 允许免费、非商业地分享和再分发原版或修改版，但必须同时提供许可证文本和版权声明。
- **禁止商业用途**，包括出售软件或修改版、收费提供下载或访问，以及将软件用于收费产品或服务。
- 不得把本项目包装成收费模块、付费功能或付费服务。

本许可证只适用于本项目维护者有权许可的原创代码和文档，不会改变第三方依赖、Android/AOSP、LineageOS 或其他上游组件各自的许可证。使用、修改或分发这些第三方内容时，仍须遵守其原有许可。

注意：本项目采用非商业许可证，不是 OSI 定义下的开放源代码许可证；公开源代码不等于授予商业使用权。
