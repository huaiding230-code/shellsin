# 来电自动接听与号码显示伪装（LSPosed）

一个面向 LineageOS 24.0 的 LSPosed 模块，包含三项彼此独立的功能：电话应用中的来电自动接听、通话记录显示号码编辑，以及短信会话显示号码编辑。

模块不替换系统电话或短信应用。它分别在现有的 `com.android.dialer` 和 `com.android.messaging` 进程中扩展界面与来电处理逻辑。

## 功能

### 来电自动接听

- 在系统电话应用的“设置”页面增加“自动接听”开关。
- 开关默认关闭，状态保存在电话应用进程可访问的本地私有偏好中。
- 开启后，只处理**来电方向为 incoming 且当前状态为 ringing** 的电话。
- 通过 Android Telecom 的 `Call.answer(videoState)` 接口接听，沿用当前来电的视频状态；不模拟点击接听按钮。
- 不处理拨出电话，也不对非响铃状态的电话执行自动接听。

### 通话记录显示号码

- 长按通话记录的号码信息区域，会在系统原有上下文菜单中增加“修改显示号码”入口。
- 编辑时只接受连续的 11 位数字；保存后按 Dialer 的 3-4-4 样式显示，例如 `138 0013 8000`。
- 保存后立即更新当前行号码，并针对修改后的号码调用 Dialer 自带的离线归属地查询；查询完成后直接更新当前行归属地。
- 归属地结果按通话记录 ID、号码和国家/地区代码缓存，成功结果和空结果都会缓存；后续匹配时直接读取，不重复查询。
- 真实通话记录号码、拨号、复制、短信、拦截和举报操作均保持原样。

### 短信会话显示号码

- 在 LineageOS 系统短信应用的会话列表中，长按会话标题会出现“修改显示号码”入口。
- 进入单人短信会话后，长按顶部会话标题也能打开相同入口。
- 编辑时只接受连续的 11 位数字；保存后会话列表标题和聊天页顶部标题均显示为 3-4-4 格式，例如 `138 0013 8000`。
- 仅处理单人手机号会话；群聊、邮箱地址及非 11 位号码不启用此入口。
- 显示覆盖按会话 ID 保存在本机。可在编辑窗口中恢复原号码。
- 只更改会话列表和聊天页标题的 TextView，不更改短信/MMS 数据库、联系人/参与者数据或真实发送目的号码。发送、回复、拨号及联系人操作仍使用原始数据。
- 该功能不改写短信内容、短信发送号码或运营商侧的发送身份，也不修改通知中的发送者数据。

## 工作方式

模块由 LSPosed 加载，目标包名为：

| 应用 | 包名 | 功能 |
| --- | --- | --- |
| LineageOS 系统电话 | `com.android.dialer` | 自动接听、通话记录显示号码编辑 |
| LineageOS 系统短信 | `com.android.messaging` | 短信会话显示号码编辑 |

主要 Hook 点：

| 用途 | 目标 |
| --- | --- |
| 注入自动接听设置开关 | `com.android.dialer.app.settings.DialerSettingsActivity$PrefsFragment.onCreatePreferences(Bundle, String)` |
| 同步开关显示状态 | `androidx.preference.SwitchPreferenceCompat` 的视图绑定过程 |
| 处理来电 | `CallAutoAnswerHook`：`com.android.incallui.InCallServiceImpl.onCallAdded(Call)` |
| 编辑通话记录显示号码 | 独立入口 `CallLogDisplayNumberModule`：通话记录号码区域的上下文菜单与 `CallLogAdapter.loadData(...)` |
| 编辑短信会话显示号码 | 独立入口 `SmsDisplayNumberModule`：`ConversationListItemView.setConversationName()` 和 `ConversationFragment.updateActionBar(ActionBar)` |

来电回调执行原始 Dialer 逻辑后，模块检查开关状态、电话状态和来电方向；全部符合条件时调用 `Call.answer(details.getVideoState())`。

各功能使用独立入口和独立偏好文件，不共享开关或覆盖数据：

| 功能 | 偏好文件 |
| --- | --- |
| 来电自动接听 | `call_auto_answer`，键名 `enabled` |
| 通话记录显示号码 | `call_log_display_number_overrides` |
| 短信会话显示号码 | `sms_display_number_overrides` |

数据通过对应目标应用的 `Context` 读写，不依赖 LSPosed Remote Preferences，也不需要独立模块服务。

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

### 修改短信会话显示号码

1. 打开 LineageOS 系统短信应用，在会话列表中长按单人会话的号码/名称标题。
2. 在弹出的菜单中点击“修改显示号码”。
3. 输入连续的 11 位数字，例如 `13800138000`，保存后列表会话标题立即显示为 `138 0013 8000`。
4. 打开该会话后，聊天页顶部标题也会显示同一号码；在顶部标题长按同样可以再次修改。
5. 在编辑窗口中选择“恢复原号码”，即可清除该会话的显示覆盖。

短信会话覆盖以会话 ID 为键，保存在短信应用自己的私有偏好文件中。列表和聊天页只在原生标题更新后替换显示文本；不会修改 `ConversationData`、`ParticipantData`、短信/MMS Provider 数据库或消息收发参数。因此，伪装号码只用于本机界面显示，不能改变短信实际发送到的号码，也不会把收到的短信改写成来自另一个号码。当前版本只支持 1 对 1、可识别为 11 位中国手机号的会话，不处理群聊和邮箱会话。

## 后台行为

模块没有自己的常驻 Service、周期任务、定时器、WakeLock 或常驻线程池。自动接听入口只响应设置页和真实来电回调。通话记录功能只在通话记录页面和用户保存修改时触发；短信功能只在会话标题绑定、聊天页标题更新及用户长按入口时触发。

通话记录功能未设置任何自定义号码时，不会执行行级号码覆盖。存在覆盖值时，列表加载 Hook 只对对应的通话记录 ID 进行显示处理；普通记录直接交回 Dialer 原有流程。已保存的号码映射在通话记录页面可见时从本地偏好中恢复，并且只加载一次。

短信功能在会话标题首次更新时从本地偏好加载已保存的覆盖映射，此后通过内存映射检查当前会话 ID。不会扫描短信数据库、轮询会话，也不会启动后台线程。保存或恢复操作只更新本地偏好和当前可见标题。

通话记录归属地查询只会在用户保存修改号码时启动一个低优先级的一次性线程；查询结束后线程退出，并通过当前行的 UI 回调更新归属地。短信显示号码功能不查询归属地，不创建额外线程。

## 兼容性

| 项目 | 要求 |
| --- | --- |
| 系统 | LineageOS 24.0 / Android 17（API 37） |
| 电话应用 | LineageOS Dialer，包名 `com.android.dialer` |
| 短信应用 | LineageOS Messaging，包名 `com.android.messaging` |
| Hook 框架 | LSPosed，Modern API |
| API 元数据 | 最低 API 101，目标 API 102 |
| ABI | 由 Android Gradle Plugin 按设备构建配置生成 |

模块依赖 LineageOS 24.0 Dialer 和 Messaging 中的类名、方法签名及界面结构。其他 ROM、Google Messages、第三方拨号器/短信应用或修改过实现的系统应用不保证兼容，即使它们使用相同包名也不代表 Hook 点一致。

## 安装与启用

1. 安装构建得到的 `Call-AutoAnswer-LSPosed.apk`。
2. 在 LSPosed 管理器的模块列表中启用“来电自动接听”。
3. 确认作用域包含系统电话应用（`com.android.dialer`）和系统短信应用（`com.android.messaging`）。
4. 按 LSPosed 的提示重启目标应用或重启系统，使模块在两个目标应用的新进程中加载。
5. 打开系统电话应用 → 设置 → 自动接听，将开关打开。显示号码编辑功能不需要额外开关，长按相应号码标题即可使用。

自动接听开关关闭时不会自动接听。需要停止模块时，可在 LSPosed 中停用模块；卸载前也应先停用。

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
3. 验证 APK 签名、包名、版本信息及 LSPosed 模块元数据，包括三个独立入口和两个目标应用的作用域。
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
    │       │   ├── CallLogDisplayNumberModule.java
    │       │   └── SmsDisplayNumberModule.java
    │       ├── res/
    │       └── resources/META-INF/xposed/
    ├── build.gradle.kts
    ├── gradle.properties
    └── settings.gradle.kts
```

## 问题反馈

反馈问题时请注明系统版本、Dialer/Messaging 来源及版本、LSPosed 版本、模块构建编号，以及问题发生时自动接听开关是否开启。请勿在公开 Issue 或日志中附带电话号码、联系人、短信内容等隐私信息。

## 许可证与使用限制

本项目中由维护者编写的代码和文档采用 **PolyForm Noncommercial License 1.0.0**，完整条款见仓库根目录的 [LICENSE](LICENSE)，官方文本见 [PolyForm Noncommercial 1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0)。

- 允许个人以非商业目的免费使用、学习、研究、测试和修改。
- 允许免费、非商业地分享和再分发原版或修改版，但必须同时提供许可证文本和版权声明。
- **禁止商业用途**，包括出售软件或修改版、收费提供下载或访问，以及将软件用于收费产品或服务。
- 不得把本项目包装成收费模块、付费功能或付费服务。

本许可证只适用于本项目维护者有权许可的原创代码和文档，不会改变第三方依赖、Android/AOSP、LineageOS 或其他上游组件各自的许可证。使用、修改或分发这些第三方内容时，仍须遵守其原有许可。

注意：本项目采用非商业许可证，不是 OSI 定义下的开放源代码许可证；公开源代码不等于授予商业使用权。
