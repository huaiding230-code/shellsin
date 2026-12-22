# 来电自动接听（LSPosed）

一个面向 LineageOS 24.0 系统电话应用的 LSPosed 模块。模块在电话设置中加入“自动接听”开关，并在符合条件的来电进入响铃状态时调用 Dialer 自身的接听接口；同时提供通话记录列表的本机显示号码编辑功能。

本项目不是独立拨号器，也不替换系统电话应用；它通过 LSPosed 在现有的 `com.android.dialer` 进程中扩展设置、来电处理和通话记录显示逻辑。

## 功能

- 在系统电话应用的“设置”页面增加“自动接听”开关。
- 开关默认关闭，状态保存在电话应用进程可访问的本地私有偏好中。
- 开启后，只处理**来电方向为 incoming 且当前状态为 ringing** 的电话。
- 通过 Android Telecom 的 `Call.answer(videoState)` 接口接听，沿用当前来电的视频状态；不模拟点击接听按钮。
- 不处理拨出电话，也不对非响铃状态的电话执行自动接听。
- 长按通话记录的号码信息区域，会在系统原有上下文菜单中增加一个**修改显示号码**入口。
- 编辑时只接受连续的 11 位数字；保存后按 Dialer 的 3-4-4 样式显示，例如 `138 0013 8000`。
- 保存后立即更新当前行号码，并针对修改后的号码调用 Dialer 自带的离线归属地查询；查询完成后直接更新当前行归属地。
- 归属地结果按通话记录 ID、号码和国家/地区代码缓存，成功结果和空结果都会缓存；后续匹配时直接读取，不重复查询。
- 真实通话记录号码、拨号、复制、短信、拦截和举报操作均保持原样，界面会标记“已修改显示”。

## 工作方式

模块由 LSPosed 加载，目标包名为 `com.android.dialer`。

主要 Hook 点：

| 用途 | 目标 |
| --- | --- |
| 注入设置开关 | `com.android.dialer.app.settings.DialerSettingsActivity$PrefsFragment` 的 `onCreatePreferences(Bundle, String)` |
| 同步开关显示状态 | `androidx.preference.SwitchPreferenceCompat` 的视图绑定过程 |
| 处理来电 | 独立入口 `CallAutoAnswerHook`：`com.android.incallui.InCallServiceImpl.onCallAdded(Call)` |
| 编辑通话记录显示号码 | 独立入口 `CallLogDisplayNumberModule`：长按通话记录号码区域时提供编辑菜单；有已保存的覆盖值时才启用对应行的显示处理 |

来电回调执行原始 Dialer 逻辑后，模块检查开关状态、电话状态和来电方向；全部符合条件时调用 `Call.answer(details.getVideoState())`。

自动接听开关使用独立偏好文件 `call_auto_answer`，键名为 `enabled`。通话记录编辑使用另一独立入口、独立偏好文件 `call_log_display_number_overrides` 和独立归属地缓存；两者不共享开关、数据或初始化代码。数据通过目标电话应用的 `Context` 读写，不依赖 LSPosed Remote Preferences，也不需要独立模块服务。

### 修改通话记录显示号码

1. 在通话记录列表中长按号码信息区域。
2. 在系统上下文菜单中点击“修改显示号码”。
3. 编辑框只接受连续的 11 位数字，例如 `13800138000`；不允许输入空格、短横线或其他符号。
4. 保存后当前行号码立即更新，显示为 `138 0013 8000` 这样的 3-4-4 格式，不必退出或重新打开通话记录页面。
5. 保存时会启动一个低优先级的一次性后台线程，调用 Dialer 自带的离线方法 `PhoneNumberHelper.getGeoDescription(Context, String, String)`，根据**修改后的号码**查询归属地。查询完成后直接更新当前可见行的归属地文字。
6. 归属地缓存以通话记录 ID、号码和 country ISO 为匹配条件。查询结果（包括空结果）会写入本地缓存；后续列表绑定遇到相同组合时直接使用缓存。再次修改号码后，旧查询结果不会覆盖新号码对应的显示。
7. 编辑窗口中的“恢复原号码”可清除该条记录的显示覆盖，并刷新当前行。

自定义号码只替换通话记录列表的显示号码。Android 通话记录数据库中的真实号码，以及拨号、复制、短信、拦截和举报操作均保持不变。Dialer 生成通话记录行内容时，模块只临时替换内存对象中的显示号码，并在本次加载结束后恢复原号码；不会把编辑后的号码写回通话记录数据库。

归属地查询使用 Dialer 自身的离线号码归属地实现，不另建号段数据库、不访问外部查询服务，也不修改 Dialer 的归属地数据源。

## 后台行为

模块没有自己的常驻 Service、周期任务、定时器、WakeLock 或常驻线程池。自动接听入口只响应设置页和真实来电回调。通话记录入口只在目标页面创建上下文菜单、恢复页面可见状态等事件触发时工作，不做通话记录轮询或后台扫描。

通话记录功能未安装任何自定义号码时，不会执行行级号码覆盖。存在覆盖值时，列表加载 Hook 只对对应的通话记录 ID 进行显示处理；普通记录直接交回 Dialer 原有流程。已保存的号码映射在通话记录页面可见时从本地偏好中恢复，并且只加载一次。

用户保存号码时，当前行号码先同步更新；随后启动一个低优先级的一次性线程查询修改后号码的归属地。查询结束后线程退出，并通过当前行的 UI 回调更新归属地。若用户在查询完成前再次修改号码，旧结果会被丢弃，不会覆盖新号码。归属地查询结果及空结果都会缓存；匹配的后续列表绑定只读取缓存，缓存不匹配时才调用 Dialer 原生离线查询方法。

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
    │       │   ├── CallAutoAnswerHook.java
    │       │   ├── CallLogDisplayNumberHook.java
    │       │   └── CallLogDisplayNumberModule.java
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
