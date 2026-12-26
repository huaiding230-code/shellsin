# Photo Editor：小票数字替换算法移植记录

## 目标与当前边界

当前只处理收据/小票上的数字字符替换。倾斜拍照、复杂背景、表格以外字体和任意场景不纳入本轮验收。

用户原始小票为 974×1615 PNG，SHA-256：
`5b2e028d08cdab136819a48de76c65639276935d3fbf8cfeeb524df35715cb29`。

这张照片是用户私有素材，不放入公开 GitHub 仓库。仓库中的 Android 私有图片回归用例只有在本地测试 assets 提供 `regression/user_receipt_5618.png` 时才执行；没有该文件时会明确 skip，不把 skip 计作通过。

## 原图上的独立参考算法结果

使用本轮独立 OpenCV 参考算法，对同一张原始 PNG 的不同位置执行七组替换。每组均通过像素审计：

| 替换 | 目标框 `(x,y,w,h)` | 供体框 `(x,y,w,h)` | 改动像素 | 区域外改动 | 供体改动 | 邻字重叠 |
|---|---:|---:|---:|---:|---:|---:|
| 3→8 | (554,1284,12,20) | (640,1284,12,20) | 238 | 0 | 0 | 0 |
| 4→9 | (601,193,11,19) | (615,193,11,18) | 221 | 0 | 0 | 0 |
| 5→0 | (752,1283,12,21) | (811,1282,12,21) | 244 | 0 | 0 | 0 |
| 6→8 | (604,256,11,19) | (618,256,11,19) | 225 | 0 | 0 | 0 |
| 7→8 | (618,288,11,19) | (633,288,11,19) | 224 | 0 | 0 | 0 |
| 2→9 | (601,163,11,18) | (614,163,11,18) | 221 | 0 | 0 | 0 |
| 5→6（对照） | (715,1525,12,26) | (731,1525,13,26) | 309 | 0 | 0 | 0 |

七组均来自同一视觉行的真实字形；没有为通过测试而使用跨行供体。数字字形保留供体原始宽高，不拉伸、不压缩。以上是本地参考实现的原图结果，不是 Android 模拟器结果。

本地完整实验报告、逐组 JSON、输出图片和 Python 原型随本次工作保存在会话工作目录；公开仓库只存放不含用户照片的生产算法和合成回归测试。

## 参考算法的完整处理顺序

1. **解码与前景分割**：保留原始分辨率；BGR 转灰度；Adaptive Gaussian、`THRESH_BINARY_INV`、blockSize=25、C=11。
2. **连通域扫描**：整图执行 8 邻域 `connectedComponentsWithStats`。OCR/人工给出的坐标只提供锚点，最终字形 bbox、面积和墨迹像素均来自原图连通域。
3. **目标与供体定位**：目标、供体必须是不同连通域；锚点半径 8 px；相同视觉行；供体高度差不超过 `max(1, round(targetHeight×0.08))`；顶部差不超过 1 px。歧义或不合格时停止。
4. **供体 alpha 恢复**：供体外围扩 1 px，3×3 膨胀形成支持掩码；用 Telea 半径 2 局部去除供体，估计背景；从原图供体最暗 25% 墨迹估计前景，再按 `I=αF+(1−α)B` 投影恢复边缘 alpha。
5. **目标背景修复**：仅修复目标连通域及其 1 px 支持边缘，Telea 半径 2。局部 patch 可以按供体原始尺寸安全扩展，但不得压缩供体。
6. **同行颜色选择**：只统计目标附近、顶部相差不超过 2 px、字高相差不超过 2 px 的同行连通域。每个字形从真实墨迹暗部选实际存在的 BGR medoid，再按 RGB 距离 14 做颜色簇多数投票；不分别平均 RGB 通道。
7. **像素合成**：在目标修复后的背景上使用供体原始 alpha 与同行真实颜色合成。供体 native size 保持不变。若供体 alpha 与目标以外的任意连通字形像素重叠，立即拒绝。
8. **严格像素审计**：变化只能出现在目标修复支持掩码与供体 alpha 的并集；供体原图必须逐像素不变；邻字重叠为 0；目标必须确实变化。任一条件失败，不返回成功结果。

## 已移植到 Android 生产流程的部分

| 生产文件 | 职责与移植内容 |
|---|---|
| `PythonReferencePixelScanner.kt` | 原图自适应前景、8 邻域组件、OCR 锚点关联、像素行 ID 和真实 bbox。 |
| `CharacterTextReplacement.kt` | 按像素行、方向、数字高度和顶部差筛选供体；生成 79 字段原字符档案；把通过筛选的供体 OCR ID 一并返回。 |
| `CanvasApp.kt` | 将前置扫描批准的供体 ID 传给 Python 重绘步骤，避免后续重新挑选另一个 OCR 近似字符。 |
| `PythonReferenceReplacement.kt` | 数字替数字时只允许使用像素扫描批准的供体；其他非数字路径保留原有选择逻辑。 |
| `Canvas/scripts/receipt_local_glyph_replacement.py` | APK 内 Chaquopy 调用的完整 Python 参考算法：真实连通域扫描、目标/供体锚定、尺寸/顶边校验、真实颜色 medoid 多数投票、供体 alpha 恢复、目标 Telea 修复、原尺寸合成、邻字重叠拒绝与最终像素审计；通过 `replace_from_bytes` 向 Android 暴露接口。 |

本次修正的核心是消除原先的双重选样：之前 Kotlin 前置阶段已经按真实像素筛选供体，但 Python 重绘阶段又按 OCR 框距离重新选供体，两个阶段可能选中不同字符。现在数字路径直接传递并使用同一份供体 ID 白名单。

## Android 回归验收

Android 模拟器构建 #554（commit `7130b3f63ca5a478aa3789ceb3127d60ac77f2b9`）已通过，JUnit 报告为 **5 tests / 0 failures / 0 errors / 0 skipped**。

实际通过的五项：
1. `pythonReferenceAlgorithmReplacesSevenDigitPairsWithoutOcrInput`：直接将合成原图和目标/供体坐标交给 APK 内 Python 算法，完全不经过 OCR 或 Kotlin 预处理，七组均通过。
2. `syntheticReceiptReplacesSevenDifferentDigitPairsOnAndroid`：现有 Android 生产路径的七组替换通过，79 字段档案完整，供体像素保持不变，邻字 alpha 重叠为 0。
3. `replacesFiveWithSixThroughTheProductionAndroidPipeline`：5→6 生产 OCR 链路通过。
4. `bundledPythonReferenceRunsOpenCvPixelReplacementOnAndroid`：Chaquopy Python/OpenCV 运行与像素替换通过。
5. `pythonReferenceScannerKeepsExactEightConnectedComponentPixels`：像素扫描连通域回归通过。

私有原图测试方法仍保留在测试源码中作为手动入口，但不加入公开 CI 自动发现，避免把私人照片放入公开仓库；本地参考算法在该原图的七组结果仍以本地原始像素审计为准，不能将其描述成 Android 模拟器实测。

Release APK 已成功构建并签名。构建与测试链接：
https://github.com/huaiding230-code/shellsin/actions/runs/51976380653

## 本轮完成状态

- **第一步：完整像素替换算法已移植。** APK 内 Python 源码与本地独立参考算法共用同一套处理步骤；OCR-free Android 合成小票七组测试已通过。
- **第二步：OCR 生产接入已通过合成回归。** OCR 提供用户目标文字与锚点；像素扫描验证供体候选；Python 再从原图重新计算真实连通域、背景、alpha、颜色和最终像素，不使用 OCR 框作为字形掩码。
- **真实私有照片的 Android 运行**仍需在不公开上传照片的本地环境中执行，当前没有把这项结果冒充成模拟器通过。

同行、字高、顶部对齐、供体原尺寸与邻字保护条件没有放宽。
