# PWLink（密码本）全端交互体验、入口架构与视觉排版重构任务书

> **适用范围**：下一会话直接执行的 UI/UX 架构重构与交互精修任务书（以 Android 端入口与导航重构为核心突破口，同步精修桌面端 Web UI，实现双端视觉语言与操作心智统一）。  
> **基准提交**：`a7f1913`（全端安全修复、热点性能优化与回归验证 531/531 通过之后）。

---

## 一、任务目标与硬性红线（Red Lines）

### 1.1 核心目标
1. **彻底重构 Android 端入口与导航骨架**：解决当前门禁启动页拥挤、顶部全局控制缺位、底部纯图标导航辨识度低、工具与设置混装二级 `TabRow` 套娃、锁库与回收站路径深埋的问题。
2. **建立双端一致的设计系统（Design System）**：统一桌面端（Web SPA）与移动端（Compose Material 3）的色彩层次、圆角/间距/字号 Tokens、密码字符三色规则及状态反馈语义。
3. **优化核心业务流排版与触控效率**：精简列表卡片视觉噪音、提升高频操作（搜账号、复制密码、看 2FA、切分组、换绑排查、局域网同步、锁库）的可达性与手势直觉，并拆分 Android `VaultScreen.kt`（2,818 行）等巨石 UI 文件。
4. **同步精修桌面端 Web UI**：将超长单列「设置与备份」弹窗重构为分栏式设置中心，精简侧边栏底部拥挤区，补齐 `< 1024px` 窄窗响应式适配与温和过渡动效。

### 1.2 绝对不可突破的红线
- **严禁触碰 `data/` 目录**：绝不读取、修改、删除或对 `data/` 运行任何测试与启动脚本；所有验证均使用临时目录。
- **零底层协议与存储破坏**：严格保持 `PWV1` 加密容器格式、密钥派生、`golden_vectors.json`、后端 HTTP API 路由与 JSON 契约、双端同步协议不变；仅重塑 UI 表现层、导航状态与前端/ViewModel 视图组合逻辑。
- **安全护栏 100% 保留**：
  - Android：`SensitiveSurfaceGuard`（`FLAG_SECURE` 强防截屏/录屏）、后台全屏防窥遮罩、默认隐私小眼睛遮罩（支持单条点亮与自定义遮蔽字段）、`SecureClipboardController` 30s 摘要清除、免解锁内存速记人工确认闸门、删组绝不删号铁律、高危二次验密。
  - Web UI：保持 `tests/test_pwgraph.py` 中的 `test_frontend_dom_ids_and_modal_reset_contract` 依赖的所有 DOM `id` 与弹窗重置契约不破坏，保留 `sanitizeQrSvg` / `safeHref` / `privacyMask` / `lockUI` 等全部 Phase 2 安全加固。
- **全量验证门禁**：改动完成后必须通过全部 Python `pytest`、Android Gradle `testDebugUnitTest :app:writeInteropClasspath`、Python ↔ Android 跨端互通测试及 JS 语法检查。

---

## 二、现状痛点源码级诊断（Android 核心 + Web 对照）

### 2.1 痛点 1：Android 全局入口与导航架构失衡（最突出）
1. **顶栏缺位、全局动作深埋**：
   - `PwGraphApp.kt:126-131` 的 `Scaffold.topBar` 仅放了一个 `Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))`，解锁后全应用**没有统一顶栏**。
   - **明暗主题切换**仅出现在未解锁门禁页（`GateScreen.kt:110`），解锁后无法在主界面直接切换。
   - **一键锁库**深埋在「底部第 5 个扳手 Tab → 顶部第 4 个子 Tab『安全设置』→ 滚屏到底部红色按钮」（`ToolsAndSettingsScreen.kt:850`），紧急锁屏需要 3 次跨层点击 + 滚屏。
2. **底部导航辨识度低**：
   - `PwGraphApp.kt:134-164` 使用 `height(56.dp)` + `label = null` + `alwaysShowLabel = false` 的纯图标 `NavigationBar`，`Hub`（图谱）、`People`（身份簿）、`Build`（工具与设置）对新用户缺少直观语义与 Material 3 选中胶囊质感。
3. **二级 `TabRow` 套娃与高频/低频混装**：
   - `ToolsAndSettingsScreen.kt:119-154` 把最高频工具（`2FA 验证器`、`局域网同步`）、维护动作（`冷备导出/导入`、`回滚快照`、`回收站`）与低频系统偏好（`安全设置`、`关于`）全塞进第 5 个 Tab 的 4 段式 `TabRow` 里，层级嵌套过深。
   - `ToolsAndSettingsScreen.kt:602` 把「回收站」藏在「同步与冷备」卡片下的一个 `AlertDialog` 中，既没有独立页面承载，也违背用户寻找删除记录的直觉。
4. **跨页跳转详情体验割裂**：
   - `PwGraphApp.kt:89-92, 195-246` 保留了通过 `pendingDetailAccountId` 强制跳回 `VAULT` 的机制，同时各业务页又各自挂载了 `AccountSheetHost`（`ToolsAndSettingsScreen.kt:158`、`IdentitiesScreen.kt`、`WatchtowerScreen.kt`、`GraphScreen.kt`），状态分散且交互不一致。

### 2.2 痛点 2：Android 启动/门禁入口（`GateScreen.kt`）拥挤、缺乏主次节奏
1. **解锁态首屏信息过载（`UnlockVaultCard`，`GateScreen.kt:411-572`）**：
   - 单张卡片内垂直堆砌了：公开提示条、指纹一键解锁按钮、PIN/主密码切换 Chip、输入框、主解锁按钮、常驻整行「用 `.key` 救援密钥文件解锁」+ 两行长说明文案（即使用户从未登记任何救援密钥，也会长期霸占视觉重心）、底部「免解锁速记一条」+「导入/切换库文件」。
2. **首次建库表单过长（`InitVaultCard`，`GateScreen.kt:228-408`）**：
   - 把「导入电脑端库」、库名、主密码/2~8 组助记词（展开后多达 16 个输入框）、本机 PIN、提示词全平铺在同一张长卡片内，缺乏分步引导，首屏压迫感强。

### 2.3 痛点 3：Android 密码库主屏（`VaultScreen.kt`）顶栏拼凑、交互隐蔽、文件巨石
1. **拼凑式顶部工具栏（`VaultScreen.kt:335-470`）**：
   - 单行硬塞 5 个造型/高度各异的控件：`[🔍 图标按钮]` `[☰ 全部(N) 胶囊]` `[★ 图标按钮]` `[⇅ 平台 胶囊]` `[👁 圆形图标(长按设置)]`。
   - 「列表 / 卡片矩阵」布局切换藏在左侧抽屉底部（`VaultScreen.kt:313-321`）；「自定义隐私遮蔽字段」藏在完全不可发现的「长按小眼睛」手势里（`VaultScreen.kt:454-460`）。
2. **列表卡片信息过载且缺快捷复制（`AccountRowCard`，`VaultScreen.kt:885-1060`）**：
   - 标题行同屏堆砌「平台名 + 分类胶囊 + `2FA` 徽章 + `备用码 N` 徽章 + 风险感叹号」，平台名稍长即被截断；移动端最常用的「快速复制密码 / 查看 2FA」必须点进详情后再点一次才能触发。
3. **单文件巨石耦合**：
   - `VaultScreen.kt` 高达 2,818 行，主视图、矩阵视图、分组抽屉、详情 Sheet、编辑器 Sheet、分组管理 Sheet 全堆在一个文件中，不利于维护与组件复用。

### 2.4 痛点 4：视觉体系未成规范 & 双端细节漂移
- `PwGraphTheme.kt` 未定义完整的 `Typography`、Spacing/Radius/Elevation Tokens；不同页面 `padding`（`10dp`/`12dp`/`14dp`/`16dp`/`20dp`）和卡片圆角/阴影不统一。
- 双端视觉细节存在漂移：
  - 深色模式背景：`style.css:41` 为 `#0d1017`，而 `PwGraphTheme.kt:68` 为 `#0E131D`；
  - 密码字符三色高亮：`style.css:28-30, 66-68` 为数字蓝 + 符号琥珀（`#d97706`/`#fbbf24`），而 `PwGraphTheme.kt:146-148` 为数字蓝 + 符号粉红（`#DB2777`/`#F472B6`）。

### 2.5 痛点 5：桌面端 Web UI（`static/index.html`、`static/style.css`、`static/app.js`）精修空间
- 门禁页 `#gate` 在展开次要折叠区（「用密钥文件解锁」「免解锁速记」）时高度膨胀，缺少更克制的分步/面板感；
- 侧边栏底部 `.sb-foot`（`index.html:152-171`）集中了「密码生成器」「2FA 验证器」「设置与备份」「锁定」「退出服务」5 项控件，视觉权重略拥挤；
- 「设置与备份」弹窗内容丰富但呈单列超长滚动，缺少左侧分类目录导航；
- 窗口宽度 `< 1024px` 时，固定三栏布局（侧边栏 + 主区 + 详情抽屉）缺少优雅的响应式折叠。

---

## 三、目标信息架构与全面重构方案

### 3.1 双端统一 Design Tokens（先定规矩，再画界面）
1. **统一色彩与密码高亮**：
   - 统一双端表面层级（App 底色 → 卡片 Surface → 次级容器 Subtle/SurfaceVariant → 悬浮 Elevated），并将 Android `ColoredPasswordText`（`PwGraphTheme.kt:146-148`）与 Web `style.css` 统一为：**数字=蓝色系，符号=琥珀色系，字母=高对比正文色**；
   - 数字/验证码/倒计时/版本号统一启用等宽表格数字（Android `fontFeatureSettings = "tnum"`，Web `.mono` 已有 `tabular-nums`）。
2. **Android 主题与基础件提取**：
   - 新增 `ui/theme/PwTokens.kt`：统一 Spacing（`xs=4dp, sm=8dp, md=12dp, lg=16dp, xl=24dp`）、Radius（`sm=8dp, md=12dp, lg=16dp, pill=999dp`）、统一 `Typography` 阶梯（页面大标题、卡片标题、正文、等宽密文、次级标签）。
   - 新增 `ui/common/PwScaffoldKit.kt`：封装统一顶栏 `PwTopBar`、分段卡片 `PwSectionCard`、设置行 `PwSettingItem`、状态胶囊 `PwStatusChip`、空状态页 `PwEmptyState` 与抽屉顶部把手 `PwSheetHeader`。

### 3.2 Android 启动与门禁页重塑（`GateScreen.kt`）
1. **已初始化解锁态（极简聚焦，主次分明）**：
   - **顶部栏**：左侧小号「离线零知识」微标，右侧主题切换按钮。
   - **中区主视觉**：居中的品牌盾牌徽标 + 密码本名称 + 克制的提示词胶囊（仅当存在 `hintText` 时展示）。
   - **唯一主焦点卡片**：
     - 若已启用生物识别：主 CTA 为「指纹 / 面容一键解锁」大触控按钮 + 可选「启动自动唤起」开关；下方柔和折叠/切换「改用 PIN / 主密码」。
     - 若未启用生物识别：直接聚焦单一输入框（PIN 默认数字键盘，可一键切主密码/助记词）+ 唯一主按钮「解锁密码本」。
   - **收拢次级入口**：
     - 去掉首页常驻的两行 `.key` 说明文字；将「切换解锁方式（主密码/助记词/PIN）」「使用 `.key` 救援密钥」「免解锁速记一条」「导入或切换本地库」收拢为卡片底部的「更多选项 ▾」触发轻量 `ModalBottomSheet`（或两枚克制的文字链，`.key` 入口仅在需要或更多面板内展示并配简要提示）。
2. **首次启动 / 未初始化态（引导式 Onboarding）**：
   - 首屏呈现干净的双卡片选择欢迎页：
     - 主推卡片（跨端用户）：「从电脑同步或导入已有密码库」（点击直接选择本地 `.db/.pwv1` 或进入扫码配对引导，如果已有 `sync` 引导可平滑衔接）；
     - 次卡片：「在手机新建零知识密码库」→ 进入 **3 步分步向导**（第 1 步：库名与主密码/助记词 → 第 2 步：快捷 PIN/指纹与提示词 → 第 3 步：确认创建），每步一屏聚焦，彻底告别 16 框同屏轰炸。

### 3.3 Android 全局导航与入口架构（彻底消灭 `ToolsAndSettingsScreen` 二级套娃）

**首选推荐信息架构：`5 栏清晰短标签底部导航` + `统一轻量顶栏` + `独立全屏设置与数据中心`**

```text
[未解锁 GateScreen] ──解锁──▶ [主工作区 Scaffold]
  ├─ 顶栏 PwTopBar (56dp，随 Tab 展示上下文标题 + 右侧至多 3 个高频入口)
  │    ├─ 左侧：当前页标题（密码库页为可点击「全部分组 ▾ (N)」抽屉切换器）
  │    └─ 右侧统一动作区：
  │         1) 页内高频开关（如密码库/身份簿的「隐私小眼睛 ▾」[点按切遮罩，旁置▾/菜单可改字段，不再靠隐蔽长按]）
  │         2) 「局域网同步」入口按钮（带状态点，直达 SyncScreen）
  │         3) 「更多 / 控制中心」齿轮入口（点击进入独立全屏「设置与数据中心」）
  │            ※ 或顶栏直接放「锁库」+「设置」二选一，确保“一键锁库”最多 1~2 步可达
  ├─ 底部导航 NavigationBar (64dp，图标 + 短中文标签 + Material 3 选中胶囊)
  │    [密码库]   [2FA]   [图谱]   [身份簿]   [体检(带风险角标)]
  └─ 全局唯一 AccountSheetHost（挂载在 PwGraphApp，任何页面点账号均原地弹详情/编辑 Sheet）

[独立全屏二级路由（无底部栏，带返回顶栏）]
  ├─ SyncScreen（局域网扫码配对 & 双端双向同步，已存在，直接由顶栏/设置中心唤起）
  └─ SettingsCenterScreen（替代原 ToolsAndSettingsScreen 杂烩桶）
       ├─ 顶部快捷操作条：[立即锁库]  [局域网同步]  [浅色/深色]
       ├─ 分组 1「安全与解锁」：指纹/面容、手机 PIN、防截屏 FLAG_SECURE、后台防窥与自动锁屏、修改主密码、救援密钥只读清单
       ├─ 分组 2「数据与维护」：冷备导出与恢复、本机回滚快照（5 份）、独立「回收站 (N)」页面
       ├─ 分组 3「实用工具」：高强度密码生成器 Sheet/子页
       └─ 分组 4「隐私与关于」：默认隐私遮蔽字段配置、版本号与手动检查更新
```

> **架构原则**：
> - 将用户日常高频使用的 **「2FA 验证器」从 2 层菜单里解放出来，升为一级底部 Tab**（覆盖「我的 2FA 一屏倒计时」+「免入库临时验码 / 扫码」）；
> - 将低频且结构重的「设置、冷备、快照、回收站、密码生成器」收归统一的 **「设置与数据中心」独立全屏路由**，消除 `TabRow` 套娃；
> - `PwGraphApp.kt` 统一承载 `AccountSheetHost`，各子 Tab 通过回调 `onOpenAccountDetail(id)` / `onOpenAccountEdit(id)` 直接在当前上下文弹出详情 Sheet，不再强行切回 `VAULT`。

### 3.4 Android 各核心页面排版与交互精修
1. **密码库主屏（拆分为模块化组件）**：
   - 将 `VaultScreen.kt`（2,818 行）按职责拆解至 `ui/vault/` 目录：
     - `VaultScreen.kt`（主容器 + 抽屉 + 多选浮动条 + FAB）
     - `VaultTopControls.kt`（统一圆角搜索药丸 + 视图切换 [列表/矩阵] + 排序 [平台/时间/最近] + 隐私菜单，全部显性可点击）
     - `AccountRowCard.kt`（严格 2～3 层信息密度：第一行 `平台名 + 置顶星标 + 风险小圆点`；第二行 `用户名 + 分类/2FA/备用码精简标签`；第三行 `绑定身份胶囊最多 2 个 + "+N"`；右侧提供高频快捷动作按钮或轻触菜单，短按进详情、长按进入多选）
     - `MatrixClustersView.kt`（统一卡片矩阵簇视觉节奏、间距与计数胶囊）
     - `AccountDetailSheet.kt`、`AccountEditorSheet.kt`、`CategoryManagementSheet.kt`（与 `SharedComponents.kt` 协同，移除重复弹窗模板）。
2. **2FA 验证器一级 Tab（`TotpScreen.kt`，从原 `ToolsAndSettingsScreen.kt` 独立拆出）**：
   - 顶部紧凑分段切换：「我的 2FA (N)」 / 「免入库临时验码」，右上提供「相机扫码 / 相册识别」入口与全局遮罩开关；优化倒计时环形/条形进度条与大号等宽验证码排版（`3位 3位` 分段展示，点击即安全复制）。
3. **关系图谱（`GraphScreen.kt`）**：
   - 悬浮顶部轻量药丸条（`1跳/2跳`、`图层筛选`、`重置/适应画面`），折叠次要图例；点击节点弹出的底部清单支持直接跳转绑定账号或查看关联详情。
4. **身份簿（`IdentitiesScreen.kt`）& 安全体检（`WatchtowerScreen.kt`）**：
   - 统一搜索框、筛选胶囊、`PwSectionCard` 与空状态组件，优化「他人身份」红框警示与体检风险组折叠展开的视觉层次。

### 3.5 桌面端 Web UI 同步优化（`static/index.html`, `static/style.css`, `static/app.js`）
1. **Token 与细节对齐**：统一深浅色板、圆角、阴影层次与过渡动效，补全按钮/卡片悬停与详情抽屉平滑显隐。
2. **门禁与侧边栏精修**：优化 `#gate-card` 内边距与折叠子面板视觉层次；梳理 `.sidebar` 底部按钮布局（主操作突出、次要辅助收敛，避免拥挤）。
3. **分栏式「设置与备份」弹窗**：在 `#modal-box` 内升级为「左侧分类目录（安全与锁屏 / 同步与云盘 / 备份与回收站 / 导入与迁移 / 救援密钥 / 隐私与关于）+ 右侧内容区」，保留所有既有表单控件 `id`（防止 `test_pwgraph.py` 回归失败）。
4. **窄窗口响应式（`< 1024px`）**：支持侧边栏收起为顶部抽屉触发器、详情抽屉全高滑入覆盖，保证分屏/小屏笔记本下的可用性。

---

## 四、分阶段实施路线（供下一会话按序推进）

- **Phase 0（开场与用户快速对齐，仅需 2 个客观确认）**：
  1. 确认底部 5 栏 Tab 结构是否采用首选方案 **`密码库 · 2FA · 图谱 · 身份簿 · 体检` + 顶栏直达「设置中心 / 同步 / 锁库」**（或用户偏好的 4 栏方案）；
  2. 确认视觉基调倾向：**「极简冷静金融级（高对比、克制边框、少阴影）」** 还是 **「现代 Material You 卡片风（柔和色块、圆润胶囊）」**。
- **Phase 1（地基拆分与 Design Tokens）**：
  - 落地 `PwTokens.kt`、`PwScaffoldKit.kt` 与双端对齐后的 `PwGraphTheme.kt`；
  - 将 `VaultScreen.kt`（2,818L）按结构无行为变化拆分为子文件，跑通 Gradle 单测。
- **Phase 2（Android 全局导航与入口重组）**：
  - 重构 `PwGraphApp.kt`（统一 `PwTopBar`、5 栏带标签 `NavigationBar`、全局 `AccountSheetHost`）；
  - 拆出独立 `TotpScreen.kt`、`SettingsCenterScreen.kt`、`TrashScreen.kt`，彻底移除 `ToolsAndSettingsScreen.kt` 二级 `TabRow`。
- **Phase 3（Android 门禁页与各主视图排版精修）**：
  - 重构 `GateScreen.kt`（精简解锁焦点 + 更多方式 Sheet + 首次双入口与 3 步建库向导）；
  - 精修 `AccountRowCard`、`VaultTopControls`、`MatrixClustersView`、`GraphScreen`、`IdentitiesScreen`、`WatchtowerScreen`。
- **Phase 4（桌面端 Web UI 视觉同步与分栏设置弹窗）**：
  - 同步优化 `static/index.html`、`static/style.css`、`static/app.js`（Token 对齐、门禁/侧边栏呼吸感、分栏设置弹窗、`< 1024px` 响应式），严守全部 DOM ID 与安全契约。
- **Phase 5（全量回归验证与真机构建检查）**：
  - `node --check static/app.js`
  - `python -m pytest tests/ --ignore=tests/test_android_interop.py -q`
  - Android Gradle（`JAVA_HOME=C:\Users\65442\jdk\jdk-17.0.2`、`ANDROID_HOME=C:\Users\65442\AppData\Local\Android\Sdk`、`GRADLE_USER_HOME=$env:LOCALAPPDATA\pwgraph-android-build\gradle-home`、`--project-cache-dir $env:LOCALAPPDATA\pwgraph-android-build\cache`）：`.\gradlew.bat --no-daemon --project-cache-dir $ProjectCacheDir testDebugUnitTest :app:writeInteropClasspath`
  - `python -m pytest tests/test_android_interop.py -q`
  - 若需要验证 APK 实体效果，可运行 `pwsh -NoProfile -File packaging/build_android.ps1 -Version "ui-rework"` 输出安装包供真机验收（不触碰 `data/`）。

---

## 五、下一会话可直接复制使用的启动提示词

```text
请读取 `docs/UI交互与布局重构任务书.md`，按其中规划对 pwlink 进行全端交互体验、安卓入口架构与视觉排版全面重构。

先向我快速确认任务书 Phase 0 中的两个设计偏好选择（导航结构方案与视觉风格基调），不要修改 `data/`，严格保持 PWV1 存储格式、API 与双端同步协议兼容，随后按 Phase 1 -> Phase 5 推进并跑通全量 Python + Android Gradle + 跨端互通测试。
```
