# 电台页点阵跑马灯 移交文档

范围：电视端「电台」页液晶屏左下那块 40×14 点阵屏（台名滚动）与它依赖的点阵字体。
手机端电台（`mobile/MobileRadioView.kt`）没有这块屏，本文不涉及。

---

## 1. 它是什么

液晶屏左下角一块固定 40 列 × 14 行的点阵画布：

- **播放中**：把当前台名用像素字体画到离屏 Bitmap，逐格采样成亮/暗格，从右向左滚动。
- **停播 / 出错 / 缓冲**：整屏留一屏暗格（alpha 34），不闪不滚。
- **台名为空**：退回随机点阵（老式 LED 屏那种随机点亮、渐暗）。

两种形态共用一个 View、一套网格：`marquee=true` 走台名，`marquee=false` 走随机点阵。
当前产品形态只用 marquee，`RadioActivity` 没有给用户切换入口。

### 为什么不直接用 TextView 的 marquee

`TextView` 的 `ellipsize="marquee"` 要求控件**持有焦点**才滚，焦点一走就停；而且它只能滚动文字，
做不出「点阵格」的观感。这里是自绘：自建网格 + 自建离屏采样，滚动节奏与液晶屏风格统一。

---

## 2. 文件清单

| 文件 | 作用 | 体量 |
| --- | --- | --- |
| `app/src/main/java/com/cubacupa/mytvbox/WaveView.kt` | 点阵画布：网格、离屏采样、跑马灯/随机点阵两种绘制 | 249 行 |
| `app/src/main/java/com/cubacupa/mytvbox/PixelFont.kt` | 点阵字体选择与换算参数（Face） | 45 行 |
| `app/src/main/assets/fonts/ark-pixel-12.ttf` | 中文点阵字体（Ark Pixel 12px，SIL OFL，已裁剪） | 1.6 MB |
| `app/src/main/assets/fonts/silkscreen.ttf` | 英文点阵字体（Silkscreen，SIL OFL） | 31 KB |
| `app/src/main/assets/fonts/NOTICE.txt` | 两个字体的来源与许可声明（随包分发） | — |
| `app/src/main/res/layout/activity_radio.xml` | `@id/wave` 节点，240dp × 80dp，`layout_marginBottom=8dp` | — |
| `app/src/main/java/com/cubacupa/mytvbox/RadioActivity.kt` | `renderLcd()` 里喂台名和播放状态 | 见 §3 |

字体许可：两个字体都是 SIL OFL 1.1，可以随 APK 分发；`NOTICE.txt` 必须留在 assets 里。
**APK 体积因此多了约 1.67 MB**（9.52 MB → 10.08 MB），这是换点阵字体的直接代价。

---

## 3. 数据流

```
RadioPlayer 状态变化
   ↓ （playing / stateText / err / cur 变化）
RadioActivity.renderLcd()                       RadioActivity.kt:461-505
   ├─ wave.text = c?.name.orEmpty()              → WaveView.text setter → rebuildText()
   └─ wave.live = playing && err.isEmpty() && stateText.isEmpty()
                                                 → WaveView.live setter → 启动/停止 Runnable
   ↓
WaveView.onDraw() 每帧
   ├─ !live            → drawOff()  一屏暗格
   ├─ marquee && bits  → drawMarquee()  文字宽度 ≤40 列则居中静止，否则取模滚动
   ├─ marquee && !bits → drawSparks()   台名为空时兜底
   └─ !marquee         → drawSparks()
```

关键点：`renderLcd()` 会在时钟每 20 秒对表、按键、EPG 刷新等时机被反复调用，**同一秒内可能调用多次**。
所以两个 setter 都必须做「值没变就直接 return」，否则每次调用都会把动画进度清零（见 §7 坑 2）。

---

## 4. 坐标与参数

### 4.1 布局

`activity_radio.xml`：`WaveView` 240dp × 80dp，父容器 `gravity=bottom`，
所以靠 `layout_marginBottom=8dp` 往上抬 8dp，避免贴住液晶屏下边。

电视 density 320 时换算实像素：480 × 160 px，一格 12 × 11.4 px（**不是正方形，横着略宽**）。
电视若换 density，格子比例会跟着变，但行列数不变。

### 4.2 常量表（`WaveView.companion object`）

| 常量 | 值 | 说明 |
| --- | --- | --- |
| `COLS` | 40 | 列数，改这个会连带改所有版式判断 |
| `ROWS` | 14 | 行数，中文占 11 行、英文占 10 行（居中） |
| `SS` | 4 | 采样超倍率；离屏画布 1 格 = 4×4 实像素 |
| `SCROLL_STEP` | 0.16f | **每帧**左移 0.16 格，60Hz 下约 9.6 格/秒 |
| `INK` | `-14142436`（#28341C） | 深墨绿，对应 `@color/lcd_ink_deep` |
| `DECAY` | 0.88f | 随机点阵模式下亮格每帧衰减系数 |
| `TEXT_FILL` | 0.86f | 文字点亮格的填充率；像素字笔画只有一格宽，留缝会断笔 |
| `SPARK_FILL` | 0.72f | 随机点阵的填充率，留大缝才像老 LED |
| 暗格 alpha | 34 | 停播时整屏、以及亮图里的底色 |
| 文字 alpha | 232 | 滚动文字的点亮格 |

`SCROLL_STEP` 是**按帧**递增，不是按时间——刷新率 50Hz 的盒子上会比 60Hz 慢 17%。
这是已知行为，不是 bug；真要统一得改成按 `帧间隔 / 16.67ms` 缩放（见 §8）。

### 4.3 滚动速度换算

```
一行文字占用的列数 textCols = ceil(measureText(台名) / SS) + 3
滚动周期 period = textCols + 6         // 6 列留白，只够断句，不留整屏空白
屏幕第 col 列取文字第 sx = (scrollX % period + period) % period + col 列
scrollX 每帧 +0.16，永不清零
```

实测：

| 台名 | textCols | 一轮耗时（60Hz） |
| --- | --- | --- |
| 5 个汉字（如「上海新闻广播」取前 5 字） | 63 | 约 7.2 秒 |
| `BBC World Service`（17 字符） | 191 | 约 20.5 秒 |

汉字按 48px 字号、12px 设计栅格：一个字 = 12 设计像素 = 12 格，5 字约 63 列（含首尾空距）。
英文按 64px 字号、2 格/设计像素：17 字符约 191 列。

**短台名（textCols ≤ 40）不滚动**，直接 `(40 - textCols) / 2` 居中静止。这是有意的：
几个字的台名滚起来反而晃眼。

---

## 5. 字体与换算（最容易出错的部分）

`PixelFont.forText(ctx, text)` 按台名是否**全 ASCII** 选字体，返回 `Face(typeface, pxPerEm, cellsPerPx)`：

| 字体 | 适用 | em 设计像素 `pxPerEm` | 每设计像素占几格 `cellsPerPx` | 实际 textSize |
| --- | --- | --- | --- | --- |
| Ark Pixel 12px | 含非 ASCII（中文台名） | 12 | 1 | 12 × 1 × 4(SS) = 48px |
| Silkscreen | 纯 ASCII（`BBC RADIO 4`） | 8 | 2 | 8 × 2 × 4 = 64px |

为什么要分两套参数：Silkscreen 的大写只有 5 设计像素高，若也按 1 格/像素，在 14 行的屏上只占 5 行，
和中文的 11 行完全不成比例。改成 2 格/像素后英文高 10 行，笔画也随之变粗，两块字看起来才像同一块屏。

### 5.1 为什么不用文泉驿点阵宋体

文泉驿点阵宋体是 **PCF / EBDT 位图字体**，Android 的字体栈（Minikin + FreeType 路径）只渲染矢量轮廓，
位图表根本不参与绘制，塞进 assets 也是白屏/豆腐块。所以中文只能用「按 12px 网格画成矢量轮廓」的像素字体
（Ark Pixel 就是这一类）。这是选型结论，不要回头再试位图字体。

### 5.2 容错

`forText` 整体 `runCatching`，字体读不出来返回 `null`；调用方退回 `Typeface.DEFAULT`，
字号退回 `(ROWS-2)*SS`。**原则：不能因为一块装饰屏把整个电台页带崩。**

---

## 6. 采样与基线（改字号/换字体必看）

`rebuildText()` 的步骤与三个必须遵守的约束：

```kotlin
val pxPerCell = face?.let { SS * it.cellsPerPx } ?: SS
textPaint.textSize = (face.pxPerEm * pxPerCell)

// 1) 画布宽度必须按 SS 算，不能按 pxPerCell 算
textCols = ceil(textPaint.measureText(s) / SS) + 3

// 2) 基线对齐到整格：ink 顶端落在格线上
val baseline = (topCell * SS - bounds.top)

// 3) 格内取平均 alpha，超过 50% 才算亮点
bits[...] = sum > 127 * SS * SS
```

- **约束 1（画布宽度）**：离屏画布是 1:1 实像素，一格宽 `SS`。英文一个设计像素横跨 2 格，
  如果按 `pxPerCell` 算列数，画布会被建窄一半，长英文台名被裁掉（历史上就发生过：
  `BBC World Service` 只画到第 9 个字符）。
- **约束 2（基线）**：`inkRows = ceil(bounds.height() / SS)`，`topCell = (ROWS - inkRows) / 2`。
  基线必须落在格线上，否则字形落在半像素位置，采样会整行错位、笔画发毛。
  踩过的坑：把「设计像素数」当成「格数」用，英文被画到屏外整段消失。
- **约束 3（采样）**：取格内**平均** alpha 而不是最大值，阈值 50%。用最大值 + 低阈值会让抗锯齿淡边
  也算亮点，笔画糊成一团；这也是「字太粗」的根因之一。

`textPaint` 另有三个必须保持的设置：

```kotlin
isAntiAlias = false     // 开抗锯齿，格子里会出灰边，采样阈值再准也没用
isSubpixelText = false  // 否则字形落在半像素上，整行错位
isLinearText = false
```

---

## 7. 踩过的坑（按现象索引）

| 现象 | 根因 | 修法 |
| --- | --- | --- |
| 文字左右镜像（反字） | 滚动取模写成 `sx = COLS - scrollX - col`，屏幕列递增时文字索引递减 | 改成 `sx = offset + col`，屏幕列与文字索引同向 |
| 跑一遍就停 / 每隔几秒从头开始 | ① 滚动周期硬重置为 0；② `renderLcd` 反复给 `wave.live` 赋同一个 `true`，setter 每次把 `scrollX` 清零 | ① 改成 `period = textCols + 6` 取模、`scrollX` 永不清零；② setter 里 `if (field == v) return` |
| 长英文台名只画到一半 | `textCols` 按 `pxPerCell` 算，画布建窄 | 按 `SS` 算（§6 约束 1） |
| 字又粗又糊 | `Typeface.DEFAULT_BOLD` + 采样取 max + 阈值过低 | 改 `DEFAULT`；改格内平均 alpha > 50% |
| 滚完要空等一大段才再来一遍 | 周期写成 `textCols + COLS`，等于整屏留白 | 改 `textCols + 6` |
| 字形上下跳动 / 错位 | 基线没对到格线、开了抗锯齿或亚像素 | §6 三条约束 |
| 换台后动画不重来 | `text` setter 有相等判断，同名不重建 | 正常行为；不同台名会 `rebuildText()` 并重置 `scrollX` |

通用教训：**自定义 View 里凡是「由外部高频调用的状态 setter」都要做相等判断**，
否则动画进度、滚动位置这类内部状态会被反复清零。

---

## 8. 怎么改（常见需求的做法与连带影响）

| 想改什么 | 改哪里 | 连带影响 |
| --- | --- | --- |
| 滚快/滚慢 | `SCROLL_STEP` | 只影响滚动；短台名（居中）不受影响。注意它是按帧的 |
| 改成按时间恒定速度 | `runnable` 里按 `now - lastFrame` 缩放步长 | 需要处理首帧与掉帧；更稳，但要重测所有台名 |
| 字形更大/更小 | 改 `ROWS` 或 `PixelFont` 的 `cellsPerPx` | 改 `ROWS` 要同步检查 `TEXT_FILL`、`activity_radio.xml` 高度、居中算法 |
| 换中文点阵字体 | 替换 `assets/fonts/ark-pixel-12.ttf`，并同步 `PixelFont.cjk()` 的 `pxPerEm/cellsPerPx` | 必须重新确认字重、是否需要裁剪字符集（不裁会撑大 APK） |
| 点阵屏换位置/尺寸 | `activity_radio.xml` 里 `@id/wave` 的宽高 | 行列数不变，格子比例会变（§4.1） |
| 停播也要轻微呼吸 | `live=false` 分支里画暗格 alpha 34 | 低配盒子上会多一份每帧重绘，谨慎 |
| 加第二块屏 / 手机端也用 | 新加 `WaveView` 实例 | 字体对象已缓存（`PixelFont` 单例），不会重复解码；但每块屏各有一个 Runnable |

改完必须回归：短中文台名（不滚、居中）、长中文台名（滚）、长英文台名（滚、不被裁）、
空台名（随机点阵）、停播（暗格）。

---

## 9. 验收清单

电视上逐条走一遍（截图或用 `uiautomator dump` 读文本都行，**不要为了看图打断正在播的电台**）：

1. 选一个 4~5 字中文台，进去就播：点阵屏应立刻出现台名，无位移、居中、笔画不断。
2. 选一个长中文台名（≥7 字）：文字从右向左匀速滚，滚完接下一轮，中间无长空白、无镜像。
3. 选 `BBC World Service` 这类长英文：整串完整出现，末尾不被裁，字高与中文接近。
4. 切台：台名换成新的之后从第 0 列重新开始，不停在旧位置。
5. 按暂停/离开页面：点阵只剩一层暗格，不闪。
6. 线路连不上（出错误文案）：同样是暗格，不滚。
7. 台名为空/缺台标：显示随机点阵，不崩。
8. 低配盒子（armeabi-v7a）上连续滚 5 分钟：不卡顿、不发热异常（每帧最多画 560 个小矩形，
   正常情况开销很低，异常时先怀疑是不是在 4K 输出下 density 变了导致尺寸暴涨）。

---

## 10. 已知缺口 / 可以继续做的

1. **速度依赖刷新率**：`SCROLL_STEP` 按帧递增，50Hz 屏偏慢。要统一得改成按帧间隔缩放。
2. **没有切换入口**：`marquee` 属性存在，但界面没有「点阵/随机」开关，产品上也没必要。
3. **只显示台名**：EPG 当前节目名、音量 OSD 都没有上这块屏。想加的话，
   `WaveView.text` 换内容即可，但状态优先级（错误 > 台名 > EPG）要先定。
4. **手机端没有**：`MobileRadioView` 是列表形态，没有点阵屏，`WaveView` 也只被
   `activity_radio.xml` 引用一次。
5. **格子非正方形**：240dp × 80dp 下是 12 × 11.4 px，圆点略扁。若追求方正，
   应把布局高度改成 240dp × (40/14) ≈ 68.6dp，或改行列数。
6. **`textCols` 的 +3**：注释写「前后各留一格空距」，实际是 +3（浮点 `ceil` 的余量）。
   改这里要注意长英文的裁切边界。

---

## 11. 相关设计约束（别踩）

- 液晶屏配色是固定浅绿纸底（`@color/lcd_paper` #D5E0B6）+ 深墨绿墨迹，**不跟随日夜主题**。
  电台页在浅色/深色主题下这块屏都一样，改色只改 `colors.xml` 里 `lcd_*` 这组。
- 字体许可：两个字体都是 SIL OFL 1.1，**必须保留 `assets/fonts/NOTICE.txt`**；换字体时要同步更新两处——
  `assets/fonts/NOTICE.txt`（字体目录内的声明）与 `assets/third_party_notices.txt`
  （关于页「开源许可」读的那份，已含两个字体的版权行与 OFL 1.1 全文）。
- 电台页自动播放、离开自动暂停是 `RadioActivity` 的既有行为，改跑马灯不要动这套状态机。
