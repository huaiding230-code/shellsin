# Textbelt 免费短信测试器

轻量 Android 客户端，固定使用 Textbelt 官网公开免费 Key `textbelt`。

## 功能
- 查询 `/quota/textbelt`，直接展示服务器返回的额度。
- 使用 `textbelt_test` 做官方无消耗测试，不会发送真实短信。
- 手动发送真实短信，要求确认接收者已同意。
- 使用 textId 查询短信状态。
- 不读取 SIM、通讯录或短信，不保存输入数据。

## 免费额度
官网说明免费 Key 每天 1 条，但并未在该说明中明确写出按用户/IP独立还是共享。请以应用中的额度接口实际响应为准。不要把额度规则建立在猜测上。

## 隐私
请求直接发送给 Textbelt。服务方可处理请求 IP、收件号码和正文。发送号码由 Textbelt 提供，不使用本机 SIM；这只隐藏本机号码，不代表对服务商匿名。周期性短信应标明发送者并提供 STOP 退订方式。只向已同意接收的号码发送。

## 构建
需要 JDK 21、Gradle 9.9.4、Android SDK 37 和 Build Tools 37.0.0。
```sh
gradle :app:assembleDebug --no-daemon
```
APK：`app/build/outputs/apk/debug/app-debug.apk`。
