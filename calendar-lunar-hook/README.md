# 日历农历补充（LSPosed）

独立 LSPosed 模块，只扩展 LineageOS 24.0 自带的 Etar 日历，不替换、不重打包、不覆盖系统日历 APK。

## 功能

- 月视图日期格子显示农历日期。
- 显示传统节日、阳历节日和二十四节气。
- 周六、周日显示“休”。
- 中国法定节假日显示“休”。
- 官方调休工作日显示“班”，优先于周末休息规则。
- 当前内置法定假期数据更新到 2027 年。

## 运行方式

目标应用：`org.lineageos.etar`。

模块在 Etar 原有的 `LunarUtils.showLunar()` 和 `LunarUtils.get(...)` 接口处 Hook。月视图本来就会将 `LunarUtils.get()` 填充的日期文字绘制在阳历数字下方，因此不需要替换 Canvas、不改变日期格子的触摸处理，也不修改日历数据库。

农历和节气使用随 APK 打包的 `cn.6tail:lunar:1.7.9`。法定假期使用该版本内置数据。运行时不访问网络、不查询网站、不连接农历 ContentProvider。

原来的高通农历数据加载入口被短路，避免对不存在或不需要的农历 Provider 发起查询。日期计算结果最多缓存 512 条；法定假期按年份建立最多 6 年的进程内缓存。没有 Service、定时器、轮询、ContentObserver、WakeLock 或自建常驻线程。

## 安装

1. 安装 `Calendar-Lunar-LSPosed.apk`。
2. 在 LSPosed 中启用“日历农历补充”。
3. 作用域只勾选 LineageOS 日历：`org.lineageos.etar`。
4. 强制停止日历，再重新打开。

模块不需要单独启动界面或设置页面。

## 兼容性

- LineageOS 24.0 Etar，源码基线：`LineageOS/android_packages_apps_Etar` 的 `lineage-24.0`。
- LSPosed Modern API 102。
- 仅对上述 Etar 类名和方法签名进行 Hook。其他 ROM 或替换过 Etar 实现的版本需重新核对 Hook 点。

## 假期数据范围

lunar-java 1.7.9 内置的中国法定假期安排目前更新至 2027 年。未来年份需要更新该依赖版本；没有官方数据的年份仍显示农历、节日、节气和普通周末，不会猜测调休安排。

## 第三方许可

农历计算使用 6tail/lunar-java 1.7.9，采用 MIT License。许可证随 APK 放在 `assets/licenses/lunar-java-LICENSE.txt`。
