# 电话归属地补充数据库

这是通话记录号码编辑功能的独立数据组件，不与自动接听或短信伪装共用状态、缓存或生命周期。

## 查询顺序

1. 通话记录编辑功能先调用 LineageOS Dialer 原生离线归属地方法。
2. 原生返回有效省市结果时直接使用，不打开本地数据库。
3. 原生返回空值或任何国家级名称（例如“中国”“美国”“United States”）时，对 11 位中国手机号格式执行补充查询；不再让 SIM/网络的 `countryIso` 阻断本地号段匹配。
4. 补充查询按号码前七位二分查找；未命中时保留原生结果。

## 低功耗与存储

- 数据文件不会在拨号器启动时复制或加载。
- 第一次发生原生未命中时，使用 LSPosed API 提供的模块 `ApplicationInfo.sourceDir`，直接从模块 APK 的 ZIP 资源 `assets/phone_geo/phone.dat` 复制到 Dialer 私有目录 `files/call_log_geo/phone.dat`；不再通过 Dialer 的 `createPackageContext()` 跨包查找模块。
- 复制时校验版本、文件长度和索引区结构，然后以只读方式内存映射。
- 当前 Dialer 进程只映射一次；后续查询直接复用映射并二分查找，不构建 HashMap、不使用 SQLite。
- 不新增 Service、监听器、周期任务、WakeLock 或常驻线程。
- 原有通话记录缓存升级到 `geo_v6`，不再让旧版空结果缓存挡住补充查询。

## 数据源

- 上游项目：<https://github.com/kurisu994/phone_data>
- 固定数据提交：`da7649e986eed8f9a24c5ded6895014708ff0eaf`
- 数据版本：`2502`（2025-02）
- 索引数：517,259
- 文件长度：4,665,431 字节
- Git blob SHA-1：`9f7c951cda9f8513074f753c720c05d4f005a01a`

构建脚本会从固定提交下载数据库，并验证文件长度及 Git blob SHA-1，验证失败则停止构建。数据库不需要在运行时联网。数据库数据资源采用 MIT License，完整文本位于本目录的 `LICENSE`，来源说明位于 `NOTICE.md`。

## 本地构建

在模块根目录执行：

```sh
bash phone_geo/fetch_database.sh
gradle :app:assembleDebug --no-daemon
```


## 普通通话记录接入

- 独立入口：`CallLogGeoFallbackModule`，与号码伪装编辑器、自动接听和短信伪装分开注册。
- 接入点：LineageOS Dialer 的 `CallLogListItemHelper.updatePhoneCallDetails(PhoneCallDetails)`。该方法在工作线程中执行，且原生/联系人归属地已经完成填充，随后才计算列表的归属地与日期文本。
- 原生已有省市信息时直接沿用；原生为空或只返回国家名称时，才对 11 位号码执行本地号段查询，并在计算显示文本前更新当前详情对象。
- 不修改 Android 通话记录数据库，不新增 Service、监听器、定时任务或常驻线程。
- 查询结果使用独立数据库组件内的 256 项进程内 LRU 缓存，避免列表重复绑定同一号码时反复二分查找。
