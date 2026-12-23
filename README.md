# 来电与系统扩展（LSPosed）

一个面向 LineageOS 24.0 的 LSPosed 模块，包含相互独立的电话、短信、日历和桌面功能：来电自动接听、通话记录显示号码编辑、短信记录伪装、Etar 日历农历与节假日显示，以及 Trebuchet 桌面图标与名称编辑。

模块不替换系统电话、短信或日历应用。各功能在自己的目标进程中独立工作，不共享开关、数据或后台任务。桌面编辑只在系统桌面进程加载，不会让电话、短信或日历进程加载桌面 Hook。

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
- 保存后立即更新当前行号码；归属地先查询 Dialer 自带的离线数据，只有原生结果为空或只有“中国/China”等国家名称时，才查询随模块 APK 附带的本地号段数据库。
- 补充数据库只处理中国大陆 11 位手机号，按前七位二分查找；首次发生原生未命中时才复制到 Dialer 私有目录，之后直接读取本地只读映射文件。
- 结果按通话记录 ID、号码和国家/地区代码缓存，成功结果和空结果都会缓存；旧版 `geo_v2` 空缓存不会阻止新版补充查询。
- 真实通话记录号码、拨号、复制、短信、拦截和举报操作均保持原样。

### 短信记录伪装

- 在短信会话中长按一条具体短信，使用原有的消息操作菜单中的“伪装短信”入口。
- 编辑窗口可以分别修改这条短信的**正文、显示号码和发送时间**。
- 时间输入格式为 `yyyy-MM-dd HH:mm:ss`，保存后按短信应用自身的日期/时间样式显示。
- 单人会话的号码伪装应用于该会话的列表标题和聊天页标题；群聊则只替换当前这条消息显示的发送方号码。
- 正文和时间按消息 ID 单独保存；重新进入会话后仍能恢复伪装显示。
- 编辑窗口提供“恢复原始短信”，可清除这条消息的正文、时间和号码覆盖。
- 原有复制、转发、删除、详情等消息菜单功能保留。

短信伪装只替换 Messaging 界面中的显示内容，不新增或修改真实短信。短信正文、发送/接收时间、发送方号码和会话参与者数据都不会写回短信数据库或 Telephony Provider；发送、回复、拨号、通知和运营商侧通信仍使用原始数据。因此它只用于本机界面展示，不会生成真实短信，也不会改变实际发送目的号码或发送身份。

### 日历农历与节假日

- 在 LineageOS 自带的 Etar 日历中显示农历日期。
- 显示传统节日、阳历节日和二十四节气。
- 周六、周日及法定节假日显示“休”，官方调休补班日显示“班”。
- 使用离线 `cn.6tail:lunar:1.7.9` 计算并缓存结果，假期数据内置至 2027 年。
- 只 Hook Etar 原有农历显示接口，不替换系统日历 APK，不修改日历数据库，也不连接网络或农历 ContentProvider。

### 桌面图标与名称编辑

- 在 Trebuchet 桌面长按应用图标，使用原有编辑菜单中的“编辑”入口。
- 可修改该应用的显示名称和图标；保存后只刷新对应应用图标，不重载整个桌面图标列表。
- 名称和图标映射保存在模块自己的本地 Provider 中，图标文件保存在模块私有目录；桌面进程只在用户保存或恢复时读取配置。
- 图标来源和名称缓存 Hook 仅在一次明确的保存/恢复刷新期间临时安装，刷新后立即解除；不设置常驻监听器、定时器、Service 或后台任务。
- 本次合并不迁移独立版桌面模块的旧配置和图片，首次使用需要重新设置。

## 工作方式

模块由 LSPosed 加载，目标包名为：

| 应用 | 包名 | 功能 |
| --- | --- | --- |
| LineageOS 系统电话 | `com.android.dialer` | 自动接听、通话记录显示号码编辑 |
| LineageOS 系统短信 | `com.android.messaging` | 短信记录正文、号码和时间伪装 |
| LineageOS 日历 Etar | `org.lineageos.etar` | 农历、节日、节气、休息和补班标记 |
| LineageOS Trebuchet | `com.android.launcher3` | 桌面图标和名称编辑 |

主要 Hook 点：

| 用途 | 目标 |
| --- | --- |
| 注入自动接听设置开关 | `com.android.dialer.app.settings.DialerSettingsActivity$PrefsFragment.onCreatePreferences(Bundle, String)` |
| 同步开关显示状态 | `androidx.preference.SwitchPreferenceCompat` 的视图绑定过程 |
| 处理来电 | `CallAutoAnswerHook`：`com.android.incallui.InCallServiceImpl.onCallAdded(Call)` |
| 编辑通话记录显示号码 | 独立入口 `CallLogDisplayNumberModule`：通话记录号码区域的上下文菜单与 `CallLogAdapter.loadData(...)` |
| 伪装短信记录 | 独立入口 `SmsSpoofModule`：`ConversationMessageView.bind(Cursor, boolean, String)`、消息长按操作菜单、`ConversationFragment.updateActionBar(ActionBar)` 和会话列表标题绑定 |
| 日历农历 | 独立入口 `CalendarLunarHook`：`LunarUtils.showLunar()`、`LunarUtils.get(...)` 和厂商农历加载入口 |
| 桌面图标与名称 | 独立入口 `LauncherIconHook`：Trebuchet 长按菜单、指定应用图标/名称缓存生成和单项刷新 |

来电回调执行原始 Dialer 逻辑后，模块检查开关状态、电话状态和来电方向；全部符合条件时调用 `Call.answer(details.getVideoState())`。

各功能使用独立入口和独立偏好文件，不共享开关或覆盖数据：

| 功能 | 偏好文件 |
| --- | --- |
| 来电自动接听 | `call_auto_answer`，键名 `enabled` |
| 通话记录显示号码 | `call_log_display_number_overrides` |
| 短信记录伪装 | `sms_spoof_display_overrides` |

数据通过对应目标应用的 `Context` 读写，不依赖 LSPosed Remote Preferences，也不需要独立模块服务。

### 修改通话记录显示号码

1. 在通话记录列表中长按号码信息区域。
2. 在系统上下文菜单中点击“修改显示号码”。
3. 编辑框只接受连续的 11 位数字，例如 `13800138000`；不允许输入空格、短横线或其他符号。
4. 保存后当前行号码立即更新，显示为 `138 0013 8000` 这样的 3-4-4 格式，不必退出或重新打开通话记录页面。
5. 保存后启动一个低优先级的一次性查询线程，先调用 Dialer 的 `PhoneNumberHelper.getGeoDescription(Context, String, String)`。原生有省市结果时立即采用，不读取补充数据库；原生为空或只有国家名称时，才按中国大陆手机号前七位查询本地数据库。
6. 数据库首次需要时从模块 APK 复制到 Dialer 私有目录 `files/call_log_geo/phone.dat`，校验版本和文件结构后只读内存映射；进程内复用该映射，后续查询只进行二分查找，不重新复制、不重新加载整表。
7. 归属地缓存以通话记录 ID、号码和 country ISO 为匹配条件，结果（包括空结果）都会缓存。缓存版本升级为 `geo_v3`，旧版空结果会重新执行原生优先和数据库补查；再次修改号码后，旧查询结果不会覆盖新号码对应的显示。
8. 编辑窗口中的“恢复原号码”可清除该条记录的显示覆盖，并刷新当前行。

自定义号码只替换通话记录列表的显示号码。Android 通话记录数据库中的真实号码，以及拨号、复制、短信、拦截和举报操作均保持不变。Dialer 生成通话记录行内容时，模块只临时替换内存对象中的显示号码，并在本次加载结束后恢复原号码；不会把编辑后的号码写回通话记录数据库。

归属地查询仍以 Dialer 自身的离线实现为第一优先级。补充库是独立的 `phone_geo` 组件，只在原生未命中时读取，不访问在线查询服务，也不修改 Dialer 原有数据源。

### 伪装短信记录

1. 打开 LineageOS 系统短信应用，进入需要修改的会话。
2. 长按需要伪装的那一条短信，在原有消息操作菜单中点击“伪装短信”。
3. 分别编辑短信正文、号码和发送时间。号码不限定为 11 位，可填写普通手机号或短信服务短号码。
4. 点击“保存”后，当前消息显示为修改后的正文和时间；号码按会话类型显示。
5. 单人会话的号码作为会话对端号码显示在会话列表和聊天页顶部；群聊的号码只替换当前消息气泡的发送方号码。
6. 再次长按同一条短信并进入编辑窗口，可继续修改；选择“恢复原始短信”即可删除该条消息的全部伪装值。

每条短信的正文和时间以消息 ID 为键保存在模块私有偏好中。单人会话号码以会话 ID 为键保存，群聊的发送方号码以消息 ID 为键保存。消息重新绑定时只读取本地覆盖值并替换对应 TextView，不会修改 `ConversationMessageData` 的原始内容、时间戳、参与者或数据库记录。

此功能是**现有短信的本机显示伪装**，不是短信发送器，也不插入新的短信记录。短信应用的复制、转发、删除、发送、回复、通知和其他系统操作仍使用原始短信数据；伪装内容不会发送给任何联系人。

## 后台行为

模块没有自己的常驻 Service、周期任务、定时器、WakeLock 或常驻线程池。自动接听入口只响应设置页和真实来电回调。通话记录功能只在通话记录页面和用户保存修改时触发；短信伪装只在消息绑定、会话标题更新及用户长按消息进入编辑时触发。

通话记录功能未设置任何自定义号码时，不会执行行级号码覆盖。存在覆盖值时，列表加载 Hook 只对对应的通话记录 ID 进行显示处理；普通记录直接交回 Dialer 原有流程。已保存的号码映射在通话记录页面可见时从本地偏好中恢复，并且只加载一次。

用户保存通话记录号码时，当前行号码先同步更新；随后只启动一个低优先级的一次性查询线程。它先查 Dialer 原生归属地，只有原生无省市结果时才首次复制并打开本地数据库。复制完成后线程退出；数据库映射在当前 Dialer 进程内复用，没有额外 Service、周期任务、监听器或常驻线程。后续相同号码读取缓存，不重复查询；旧查询不会覆盖用户再次编辑后的号码。

短信伪装不执行后台查询，也不启动线程。覆盖映射在短信进程中首次需要时从本地偏好加载一次；后续消息绑定只执行消息 ID 的内存映射查找。保存或恢复操作只更新本地偏好和当前可见界面。

日历功能只在 Etar 进程中安装 Hook，日期与假期数据全部本地计算，最多缓存 512 条日期结果和 6 年假期数据；不创建 Service、定时器、轮询、ContentObserver、WakeLock 或自建常驻线程。\n\n桌面功能只在 `com.android.launcher3` 进程执行。长按菜单入口保留原有工作方式；图标源和名称缓存 Hook 仅在用户保存或恢复某个项目时短暂启用，完成单项缓存刷新后解除。桌面编辑数据与电话、短信、日历数据完全分开。

## 兼容性

| 项目 | 要求 |
| --- | --- |
| 系统 | LineageOS 24.0 / Android 17（API 37） |
| 电话应用 | LineageOS Dialer，包名 `com.android.dialer` |
| 短信应用 | LineageOS Messaging，包名 `com.android.messaging` |
| 日历 | LineageOS Etar，包名 `org.lineageos.etar` |
| 桌面 | LineageOS Trebuchet，包名 `com.android.launcher3` |
| Hook 框架 | LSPosed，Modern API |
| API 元数据 | 最低 API 101，目标 API 102 |
| ABI | 由 Android Gradle Plugin 按设备构建配置生成 |

模块依赖 LineageOS 24.0 Dialer、Messaging、Etar 和 Trebuchet 中的类名、方法签名及界面结构。其他 ROM、第三方拨号器/短信应用、替换日历或桌面，以及修改过实现的系统应用不保证兼容，即使它们使用相同包名也不代表 Hook 点一致。

## 安装与启用

1. 安装构建得到的 `Call-AutoAnswer-LSPosed.apk`。
2. 在 LSPosed 管理器的模块列表中启用“来电与日历扩展”。
3. 确认作用域包含系统电话（`com.android.dialer`）、系统短信（`com.android.messaging`）、Etar 日历（`org.lineageos.etar`）和 Trebuchet 桌面（`com.android.launcher3`）。
4. 如果之前安装过独立版桌面图标模块，先在 LSPosed 中停用并卸载，避免桌面 Hook 重复执行。
5. 如果之前安装过独立版“日历农历补充”，先在 LSPosed 中停用并卸载它，避免同一组 Etar Hook 重复执行。
6. 按 LSPosed 的提示重启目标应用或重启系统，使模块在四个目标进程的新进程中加载。
7. 打开系统电话应用 → 设置 → 自动接听，将开关打开。通话记录与短信伪装、桌面图标编辑功能不需要额外开关，长按相应项目即可使用。

自动接听开关关闭时不会自动接听。需要停止模块时，可在 LSPosed 中停用模块；卸载前也应先停用。

## 构建

### 环境

- JDK 21
- Android SDK Platform 37
- Android Build Tools 37.0.0
- Gradle 9.9.4
- Android Gradle Plugin 9.2.1

项目使用 libxposed Modern API 102（编译依赖），以及 `cn.6tail:lunar:1.7.9` 农历计算库。

### 本地调试构建

在仓库根目录执行：

```sh
cd call-auto-answer-module
bash phone_geo/fetch_database.sh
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
3. 验证 APK 签名、包名、版本信息、农历库许可证及 LSPosed 模块元数据，包括七个独立入口和四个目标包的作用域。
4. 生成 `SHA256SUMS.txt`，并将 APK 与校验文件上传为 `Call-AutoAnswer-LSPosed` Artifact。

Artifact 默认保留 14 天。下载后可使用校验文件核对 APK 完整性。

## 项目结构

```
.
├── .github/workflows/build-call-auto-answer-module.yml
└── call-auto-answer-module/
    ├── app/src/main/
    │   ├── java/dev/shell/
    │   │   ├── callautoanswer/       # 电话、短信和桌面功能（各自独立 Hook）
    │   │   └── calendarlunar/        # 日历功能，独立 Hook 和数据类
    │   ├── assets/licenses/lunar-java-LICENSE.txt
    │   └── resources/META-INF/xposed/
    ├── phone_geo/
    ├── phone_lookup/
    └── Gradle 构建文件
```

## 问题反馈

反馈问题时请注明系统版本、Dialer/Messaging 来源及版本、LSPosed 版本、模块构建编号，以及问题发生时自动接听开关是否开启。请勿在公开 Issue 或日志中附带电话号码、联系人、短信内容等隐私信息。

## 许可证与使用限制

本项目中由维护者编写的代码和文档采用 **PolyForm Noncommercial License 1.0.0**，完整条款见仓库根目录的 [LICENSE](LICENSE)，官方文本见 [PolyForm Noncommercial 1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0)。

- 允许个人以非商业目的免费使用、学习、研究、测试和修改。
- 允许免费、非商业地分享和再分发原版或修改版，但必须同时提供许可证文本和版权声明。
- **禁止商业用途**，包括出售软件或修改版、收费提供下载或访问，以及将软件用于收费产品或服务。
- 不得把本项目包装成收费模块、付费功能或付费服务。

本许可证只适用于本项目维护者有权许可的原创代码和文档，不会改变第三方依赖、Android/AOSP、LineageOS 或其他上游组件各自的许可证。通话记录归属地使用的第三方 `phone.dat` 数据资源单独采用 MIT License；其来源、固定版本和校验值记录在 `call-auto-answer-module/phone_geo/NOTICE.md`，对应 MIT 文本也会随模块 APK 打包。使用、修改或分发这些第三方内容时，仍须遵守其原有许可。

注意：本项目采用非商业许可证，不是 OSI 定义下的开放源代码许可证；公开源代码不等于授予商业使用权。
