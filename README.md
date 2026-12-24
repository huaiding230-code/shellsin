# LOS扩展（LSPosed）

面向 LineageOS 24.0 的 LSPosed 模块，把电话、短信、日历和 Trebuchet 桌面的若干可选功能整合在一个 APK 中：来电自动接听、通话记录归属地补充与特服号码名称、通话记录显示号码编辑、短信记录编辑、Etar 农历节日显示，以及桌面图标和名称编辑。

模块不替换系统应用。各功能按目标应用进程独立加载；电话相关功能同在 Dialer 进程中，但使用各自的 Hook 和开关。模块不依赖常驻后台服务。

## 功能

### 来电自动接听

- 在 LineageOS 电话应用的设置页增加 `AutoAns` 开关，默认关闭。
- 只有开关开启时才安装来电处理 Hook；关闭开关会卸载该 Hook。
- 仅在电话为**来电方向**且状态为**响铃中**时调用 Android Telecom 的 `Call.answer(videoState)` 接听接口。
- 不处理拨出电话，也不对已接通或其他状态的电话执行接听。

### 通话记录：归属地、特服名称与显示号码编辑

通话记录包含三项彼此独立的处理：

1. **原生归属地补充**：先保留 LineageOS Dialer 的原生归属地结果。只有号码是中国大陆 11 位手机号，且原生结果为空或只显示国家/地区名称时，才使用随 APK 提供的本地号段数据补充归属地。数据库按手机号前七位查找，首次需要时才复制到 Dialer 私有目录并以只读方式映射；不访问在线查询服务。
2. **特服号码名称**：只有 Dialer 原生没有给出显示名称、且不是语音信箱号码时，才按本地特服/企业服务号码库精确匹配名称。联系人名称和 LineageOS 原生名称优先保留；普通 11 位手机号及以 0 开头的区号座机号码不会被当作特服号码处理。
3. **修改通话记录显示号码**：在电话应用设置页打开 `CL Spoof` 后，长按通话记录号码区域即可编辑。输入只允许数字字符；当前实现没有强制固定长度。11 位手机号按 3-4-4 分组显示，座机按区号规则分组，短号码保留数字形式；若号码命中特服库，则优先显示对应名称。

显示号码编辑只影响 Dialer 列表中的显示字段，不会改写 Android 通话记录数据库里的真实号码。拨号、复制、短信等原有操作仍使用真实号码。保存时当前行号码先更新，再用一次低优先级查询同时处理特服名称和归属地，完成后刷新当前行；之后列表恢复显示时读取本地保存的号码映射和归属地缓存。该编辑功能默认关闭；关闭 `CL Spoof` 不会删除已经保存的号码映射。

### 短信记录编辑

- 在 Messaging 短信主列表右上角的三点菜单中打开 `SMS Spoof` 开关，默认关闭。开启后，进入会话并长按一条已存储的 SMS 短信，可在消息操作菜单中选择“伪装短信”。
- 编辑项包括短信正文、显示号码和时间，时间格式为 `yyyy-MM-dd HH:mm:ss`。
- **单人会话**：正文和时间修改所选短信；号码修改该会话的对端号码及对应的本机会话/发送方关联。
- **群聊**：正文、时间和发送方号码只修改所选短信。
- 保存会先备份原始记录，再更新本机 Android Telephony SMS Provider 和 Messaging 自己的数据库。它不是单纯替换界面文字，也不会发送新短信或改变对方设备、运营商侧已经存在的记录。
- 首次保存后可使用“恢复原始短信”还原备份的正文、号码、时间和对应会话关联。关闭 `SMS Spoof` 只关闭编辑入口，不会自动恢复已经修改的记录；需要恢复时应在开关开启状态下逐条执行“恢复原始短信”。
- 当前只支持有系统 SMS 记录的短信，不支持 MMS 等其他消息类型。

### 日历农历与节假日

- 在 LineageOS 自带的 Etar 日历中补充农历日期、传统节日、阳历节日和二十四节气；按 Etar 请求的显示格式提供相关农历信息。
- 周六、周日显示“休”；内置节假日数据中的休息日显示“休”，调休补班日显示“班”。
- 使用 APK 内置的 `cn.6tail:lunar:1.7.9` 本地计算与节假日数据，不连接网络、不替换 Etar、不修改系统日历数据库。

### Trebuchet 桌面图标与名称编辑

- 在 Trebuchet 桌面长按应用图标，选择新增的“编辑”入口。
- 可修改所选应用在对应用户/工作资料中的显示名称和图标，也可恢复默认。
- 保存或恢复时只重建所选应用组件的图标缓存。名称和图标最终写入 Trebuchet 正常使用的图标缓存；之后桌面按原生缓存流程显示，不需要每次启动桌面都读取模块配置。
- 模块另外保存编辑映射和自定义图片文件，供后续再次编辑、恢复或在应用更新后重新生成缓存。
- 独立版桌面模块的设置文件和原始图片文件不迁移。不过，旧模块已经写入 Trebuchet 自身 IconDB 的图标/名称缓存不会被合并过程清除，因此旧外观可能继续显示；这不代表旧设置已迁移。新编辑器的“恢复默认”会强制重建所选组件的缓存，即使新模块没有旧配置记录也能恢复系统原始图标和名称。

## 工作方式

模块由 LSPosed 加载，作用域为：

| 系统组件 | 包名 | 功能 |
| --- | --- | --- |
| LineageOS Dialer | `com.android.dialer` | 自动接听、通话记录归属地补充、特服号码名称、显示号码编辑 |
| LineageOS Messaging | `com.android.messaging` | 已存储 SMS 记录编辑与恢复 |
| LineageOS Etar | `org.lineageos.etar` | 农历、节日、节气、休息日和补班标记 |
| LineageOS Trebuchet | `com.android.launcher3` | 桌面图标与名称编辑 |

独立 Hook 入口：

| 功能 | Hook 入口 / 主要位置 |
| --- | --- |
| 来电自动接听 | `CallAutoAnswerHook`：电话设置页开关、`InCallServiceImpl.onCallAdded(Call)` |
| 通话记录显示号码编辑 | `CallLogDisplayNumberModule`：通话记录上下文菜单、`CallLogAdapter.loadData(...)` |
| 普通号码归属地补充 | `CallLogGeoFallbackModule`：`CallLogListItemHelper.updatePhoneCallDetails(PhoneCallDetails)` |
| 特服号码名称 | `CallLogSpecialNumberNameModule`：`PhoneNumberDisplayUtil.getDisplayName(...)` 的原生名称缺失回退 |
| 短信记录编辑 | `SmsSpoofModule`：短信主列表菜单、会话生命周期和消息长按操作菜单 |
| 日历农历 | `CalendarLunarHook`：Etar 的 `LunarUtils.showLunar()`、`LunarUtils.get(...)` |
| 桌面图标与名称 | `LauncherIconHook`：Trebuchet 长按菜单、单个组件的图标/名称缓存生成 |

### 开关与数据保存

| 功能 | 开关位置 | 默认状态 |
| --- | --- | --- |
| 自动接听 | Dialer 设置页的 `AutoAns` | 关闭 |
| 通话记录显示号码编辑 | Dialer 设置页的 `CL Spoof` | 关闭 |
| 短信记录编辑 | Messaging 主列表右上角三点菜单的 `SMS Spoof` | 关闭 |
| 归属地补充、特服名称 | Dialer 内独立 Hook | 无额外开关 |
| Etar 农历与节假日 | Etar 内独立 Hook | 无额外开关 |
| Trebuchet 图标与名称编辑入口 | Trebuchet 长按菜单 | 无额外开关 |

开关只控制对应功能，不会把不同功能合并成同一套数据。短信原始记录备份保存在 Messaging 私有偏好中；桌面编辑映射和图片保存在模块本地 Provider/私有目录，Trebuchet 另有自己的缓存副本。

### 修改通话记录显示号码

1. 打开 LineageOS 电话应用的设置页，启用 `CL Spoof`。
2. 回到通话记录列表，长按要修改的号码区域，选择“修改显示号码”。
3. 输入连续数字，不输入空格、短横线或其他符号。当前源码只限制字符为数字，没有强制 11 位长度；11 位手机号会按 3-4-4 显示，座机按区号分组。
4. 保存后号码立即更新；随后执行一次低优先级本地查询。归属地先采用 Dialer 原生结果，只有中国大陆 11 位手机号的原生结果为空或仅为国家/地区名称时，才读取本地补充库。
5. 若输入号码是数据库收录的特服号码，显示名称会优先显示匹配名称；否则显示格式化后的号码。
6. 再次编辑时可选择“恢复原号码”，清除该条通话记录的显示覆盖并刷新当前行。

编辑后的号码只用于通话记录列表显示。Dialer 会恢复内存对象中的真实号码字段，因此不会改变系统通话记录数据库，也不会把编辑号码用于拨号或其他通话操作。

### 编辑或恢复短信记录

1. 打开 Messaging 短信主列表，点击右上角三点菜单，启用 `SMS Spoof`。
2. 进入会话，长按一条已存储的 SMS 短信，在消息操作菜单中选择“伪装短信”。
3. 修改正文、号码和时间后保存。号码不能为空；时间须符合 `yyyy-MM-dd HH:mm:ss`。
4. 单人会话修改对端号码和会话参与者关联；群聊只修改当前消息的发送方号码。正文和时间始终对应当前选中的短信。
5. 保存会实际更新本机系统短信 Provider 记录和 Messaging 数据库。原始内容、号码、时间和必要的会话关联会在首次修改前备份。
6. 需要撤销时，重新长按同一条短信，进入“伪装短信”并选择“恢复原始短信”。关闭开关不会自动撤销修改；恢复操作需要保持 `SMS Spoof` 开启。

## 后台行为与功耗

模块不创建常驻 Service、定时器、轮询任务、WakeLock 或长期驻留的工作线程。

- **Dialer**：自动接听的来电 Hook 仅在 `AutoAns` 开启时安装，关闭即卸载。归属地和特服名称查询使用 Dialer 原有的通话记录工作线程；本地索引只在首次符合条件的号码查询时加载。`CL Spoof` 关闭时不加载显示号码编辑逻辑；开启后也只在存在已保存的覆盖号码时安装行加载 Hook。
- **Messaging**：主列表只保留用于显示/切换 `SMS Spoof` 的菜单 Hook。会话生命周期和消息长按 Hook 仅在开关开启时安装；保存或恢复记录时才创建一个低优先级一次性工作线程，完成 Provider 与 Messaging 数据库更新后退出。
- **Etar**：仅在 Etar 进程中计算并缓存日期信息，使用本地数据，不创建后台任务。
- **Trebuchet**：长按菜单入口 Hook 随桌面进程加载；普通桌面启动、图标绑定和缓存读取不会向模块 Provider 查询配置。只有用户保存或恢复某个应用时，才临时安装图标来源/名称缓存生成 Hook，完成单个组件缓存刷新后立即解除。编辑器和 Provider 均按需启动，不维持后台轮询或监听器。

通话记录归属地与特服号码数据库均为只读本地索引；不会启动网络查询。短信功能会修改本机短信数据库，因此它的“一次性工作线程”只负责用户明确点击保存/恢复后的写入，不是持续运行的后台任务。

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

1. 安装 GitHub Actions 构建的 `Call-AutoAnswer-LSPosed.apk`。
2. 在 LSPosed 管理器中启用“LOS扩展”。
3. 作用域勾选 Dialer（`com.android.dialer`）、Messaging（`com.android.messaging`）、Etar（`org.lineageos.etar`）和 Trebuchet（`com.android.launcher3`）。
4. 按 LSPosed 提示重启目标应用或重启系统。
5. 按需启用功能开关：
   - Dialer 设置页：`AutoAns` 控制自动接听；`CL Spoof` 控制通话记录显示号码编辑。
   - Messaging 主列表右上角三点菜单：`SMS Spoof` 控制短信记录编辑。
   - 归属地补充、特服号码名称、Etar 农历和 Trebuchet 桌面编辑入口不需要额外开关。

如果仍安装了独立版 Trebuchet 图标编辑模块或独立版 Etar 农历模块，应先在 LSPosed 中停用并卸载旧模块，避免同一目标进程中的 Hook 重复执行。整合后的桌面功能不迁移独立版旧设置，第一次编辑时需要重新设置。

注意：关闭 `SMS Spoof` 只关闭编辑入口，不会恢复已修改的本机短信记录。需要保留原始短信时，应先逐条使用“恢复原始短信”。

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
bash phone_lookup/fetch_database.sh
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

1. 下载并校验手机号归属地数据和特服号码数据，生成 APK 所需的本地索引。
2. 配置 JDK 21、Gradle 9.9.4 和 Android SDK 37，使用 Release 签名配置构建 APK。
3. 验证 APK 签名、包名、版本信息、两份号码数据库及许可证，并检查 LSPosed 入口和四个目标包的作用域。
4. 生成 `SHA256SUMS.txt`，并将 APK 与校验文件上传为 `Call-AutoAnswer-LSPosed` Artifact。

Artifact 默认保留 14 天。下载后可使用校验文件核对 APK 完整性。

## 项目结构

```
.
├── .github/workflows/build-call-auto-answer-module.yml
└── call-auto-answer-module/
    ├── app/src/main/
    │   ├── java/dev/shell/
    │   │   ├── callautoanswer/       # 电话、短信和 Trebuchet 桌面 Hook
    │   │   └── calendarlunar/        # Etar 农历与节假日 Hook
    │   ├── assets/licenses/          # 第三方库许可证
    │   └── resources/META-INF/xposed/ # LSPosed 入口和作用域
    ├── phone_geo/                   # 中国大陆手机号归属地数据准备脚本
    ├── phone_lookup/                # 特服号码数据与只读索引生成脚本
    └── Gradle 构建文件
```

## 问题反馈

反馈问题时请注明系统版本、Dialer/Messaging 来源及版本、LSPosed 版本、模块构建编号，以及问题发生时自动接听开关是否开启。请勿在公开 Issue 或日志中附带电话号码、联系人、短信内容等隐私信息。

## 许可证与使用限制

本项目原创代码和文档采用 **PolyForm Noncommercial License 1.0.0**，完整条款见仓库根目录的 `LICENSE`，官方文本见 [PolyForm Noncommercial 1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0)。

- 允许个人以非商业目的免费使用、学习、研究、测试和修改。
- 允许免费、非商业地分享和再分发原版或修改版，但必须同时提供许可证文本和版权声明。
- **禁止商业用途**，包括出售软件或修改版、收费提供下载或访问，以及将软件用于收费产品或服务。
- 不得把本项目包装成收费模块、付费功能或付费服务。

第三方数据和依赖使用各自许可证，不随本项目许可证改变：

- 手机号归属地数据 `phone.dat` 来自 `kurisu994/phone_data`，固定版本为 2025-02，采用 MIT License；来源和校验信息见 `call-auto-answer-module/phone_geo/NOTICE.md`。
- 特服/企业服务号码数据由 `xdtianyu/PhoneNumber` 的固定上游版本生成只读索引，采用 Apache License 2.0；来源和版本信息见 `call-auto-answer-module/phone_lookup/NOTICE.md`。
- 农历计算库 `cn.6tail:lunar:1.7.9` 使用其上游许可证，许可证文本随 APK 打包。
- Android/AOSP、LineageOS 及其他第三方组件仍遵守各自原有许可证。

本项目采用非商业许可证，不是 OSI 定义下的开放源代码许可证；公开源代码不等于授予商业使用权。
