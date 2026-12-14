# 代码审查报告（2026-12-14，dev 分支 b5e4991）

本文记录对 dev 分支（提交 `b5e4991`）的一次通读审查，列出发现的 bug 和可优化整理的地方，按严重程度排序。本次只写文档，没有改动任何代码。

## 验证范围说明

审查最初在没有游戏文件和 mod 的云端环境完成，下面各条的「已复现」「代码阅读」标记就是当时的验证程度。**之后用真实游戏数据做了一轮验证，结果见文末「真实数据验证」一节**，各条标题后面也补了真实数据的结论。最初的说明如下：

- 标记为「已复现」的问题，是用最小的手写原版/mod 片段跑合并器复现的（做法和 `ScrMergeIssuesTest`、`XmlRepeatedSiblingsMergeTest` 相同：临时目录里放一个只含一个文件的 `data0.pak`，再用 `MergeContext` 串起合并）。真实文件里是否出现这些写法、影响多大，需要在本地用真实数据确认。
- 标记为「代码阅读」的问题只来自读代码，没有跑过。
- 云端只有 JDK 21（pom 要求 25），测试是加 `-Dmaven.compiler.source=21 -Dmaven.compiler.target=21 -Djava.version=21` 跑的；另外 Linux 上要临时去掉 `sevenzipjbinding-all-windows` 依赖才能初始化 7z（见中等问题第 5 条）。在这个条件下 88 个测试里合并相关的全部通过，`RealDataRegressionTest` 被跳过，`TechlandSimpleTest` 和 `TechlandSyntaxTest` 因为找不到游戏目录失败。

## 严重：会悄悄丢改动或写出坏文件

### 1. XML 无属性元素按序号配对，插入元素后整段被重复（已复现；真实文件复现）

- 位置：`mergers/xml/TechlandXmlFileVisitor.kt`，无属性元素的签名为 `element:<tag>:<index>`，index 计入所有兄弟节点。
- 现象：一个 mod 在前面插入一个元素后，后面所有无属性兄弟的序号整体后移，和原版/累积结果对不上，被当成新节点追加。

```xml
<!-- 原版 -->
<root>
  <a><c id="1"/></a>
  <b><c id="2"/></b>
</root>
<!-- mod：在最前面插入 <new id="9"/> -->
```

合并结果里 `<a>…</a>`、`<b>…</b>` 各出现两次。按 AGENTS.md 的约定，重复族应交给 `RepeatedFamilyAligner` / `FamilyDiff3`，不应靠序号做 key。

### 2. XML 叶子元素的文本内容改动被忽略（已复现；本批 mod 未触发）

- 位置：`mergers/xml/TechlandXmlFileMerger.kt`，叶子比较和 `isNodeSameAsOriginalBaseMod` 只比较属性。
- 现象：mod 把 `<title>Old</title>` 改成 `<title>New</title>`，合并结果仍是 `Old`。

### 3. XML 无主键元素把全部属性放进签名，改值后新旧两行都在（已复现；真实文件复现）

- 位置：`TechlandXmlFileVisitor.kt`，没有 id、uid、name、key、Name、type、property_id、class、n 等优先属性时，签名包含全部属性值。
- 现象：mod 把 `<param value="5"/>` 改成 `<param value="6"/>`，合并结果里两行都在。违反「签名不能包含 mod 会改的值」的约定。

### 4. SCR 同名调用签名撞车，节点被覆盖丢失（已复现；本批 mod 未触发，但 use 签名有同类撞车，见真实数据验证）

- 位置：`mergers/scr/TechlandScrFileVisitor.kt`
  - `generateFunctionCallSignature`（约 563-593 行）：用数字后缀计数，当第一个参数是数字的多参调用和同名的 0/1 参调用混在一起时，key 会重复。`F(1, a); F(); F(2);` 只得到一个 `funCall:F:1`，应为 3 个节点。mod 把 `F(1, a)` 改成 `F(1, b)` 被直接丢掉。
  - `visitMethodReferenceFunCallDecl`（约 218 行）：没有重复处理，`Obj::Set(1); Obj::Set(2);` 只剩一个节点，mod 对第一个的改动丢失。
  - `visitMacroDecl`：`$M(1); $M(2);` 同样只剩一个节点。
- 根源：`ScrContainerNode.addChild` 遇到重复 key 直接 `childrens[node.signature] = node` 覆盖。建议重复 key 时至少报警，或统一走重复族对齐。

### 5. SCR 比较时去掉了所有空白，包括字符串里的（已复现；本批 mod 未触发）

- 位置：`mergers/scr/TechlandScrFileMerger.kt` 的 `equalsTrimmed`（约 598 行）。
- 现象：`$X("a b")` 改成 `$X("ab")` 被判定为没改。建议只去掉 token 之间的空白，或按 token 比较。

### 6. JSON 在对象开头插入新键时少逗号，输出非法（已复现；本批 mod 未触发）

- 位置：`mergers/json/TechlandJsonFileMerger.kt` 的 `buildInsertText`。
- 现象：mod 在已有键之前新增键时，`previousSibling` 为空，插入文本是 `"\n    $nodeText"`，没有尾随逗号。

```json
// 原版
{ "b": 1, "c": 2 }
// mod
{ "a": 0, "b": 1, "c": 2 }
// 合并结果（非法 JSON）
{
    "a": 0
  "b": 1,
  "c": 2
}
```

容器里已有子节点时，作为第一个子节点插入应补上 `,`。

## 中等

1. **mod 扫描顺序不固定**（代码阅读）：`AppMain.kt` 用 `walk(...)` 收集 mod 没有排序，冲突时的优先顺序取决于文件系统，不同电脑结果可能不同。建议按文件名排序。
2. **同一压缩包里多个 pak 内部路径相同时被静默覆盖**（代码阅读；真实数据确认）：`tools/PakManager.kt` / `ExtractArchiveCallback.kt` 的 `archiveFileMap` 以条目名为 key，带多个选项版本 pak 的 zip 会让后面的覆盖前面的，不提示。
3. **BaseModManager 只按小写文件名建索引**（代码阅读；本批 mod 的路径修正结果正确）：不同目录的同名文件互相覆盖（最后一个生效，每次都打警告）；`ModExtractor` 的路径修正也只按文件名把 mod 文件搬到原版路径，同名不同目录时可能搬错。
4. **语法错误处理不完整**（代码阅读；真实数据确认有语法错误文件）：`mergers/AbstractFileMerger.kt` 只给 parser 加了 `SyntaxErrorListener`，没有移除默认的 `ConsoleErrorListener`（stderr 重复输出），lexer 错误不报告；报错总是归到 `context.mergeModName`，即使出错的是累积结果或原版；出错后继续用错误恢复后的树合并。
5. **pom 同时引入 Windows 和 Linux 的 sevenzipjbinding 全平台包**（已复现）：Linux 上只读到第一个 jar 的平台列表（`Windows-amd64, Windows-x86`），7z 初始化失败，CI 或 Linux 用户无法运行。建议按 profile 区分平台依赖。
6. **SCR range 没有 markSource**（代码阅读）：`TechlandScrFileMerger.kt` `handleRange`（约 229-246 行）用的是 `accumulatedModName`，采纳 mod 内容后没有调用 `markSource`，后续冲突提示里的 mod 名不对，也违反 AGENTS.md 的约定。
7. **SCR directive/use 签名包含参数值**（代码阅读；真实数据确认）：签名形如 `directive:name::values`（中间是双冒号），mod 改一个值会变成「删一个、加一个」，走删除流程。

## 低

- `-l` 语言参数在选项描述生成和 `-h` 输出之后才生效，帮助文字不跟语言走。
- `MergerFactory` 用 `lowercase(Locale.getDefault())`，土耳其语系统下 `.GUI` 会变成 `.guı`，应改为 `Locale.ROOT`。
- 三个 merger 的 catch 都是 `throw BusinessException("文件${...}合并失败")`：硬编码中文没走 `Localizations.t`，也丢掉了原始异常（cause）。`FileMergerEngine` 合并失败回退到最后一个 mod 文件时只记 message，不记堆栈（约 283 行）。
- 资源释放：
  - `BaseModManager.openArchiveConnection` 打开的 `RandomAccessFile` 没有关闭（`IInArchive.close` 不会关它）。
  - `close()` 只捕获 `IOException`，而 `IInArchive.close` 抛 `SevenZipException`，一个失败后其余都不关。
  - `ExtractArchiveCallback` 解压中途抛异常时输出流泄漏。
- 临时目录固定为 `java.io.tmpdir/SuperModMergerTemp`，启动时先删除，两个实例同时运行会互相删文件。
- 控制台交互用 `readln()`，标准输入关闭（非交互运行）时直接抛异常退出。
- `BaseModManager` 把空文件缓存成「未找到」。
- `ModExtractor` 跳过 `.dds` 时日志写的是 `rpak`。
- `SimpleArgParser` 不接受以 `-` 开头的参数值。
- `MergeContext` 文档说 `currentFileName` 是不带路径的文件名，实际传入的是相对路径。
- 测试：`TechlandSimpleTest`、`TechlandSyntaxTest` 依赖本机游戏目录却没有用 `Assume`，在其他机器上必然失败，违反 AGENTS.md。

## 整理建议

1. 三个 merger 的「比较、记录冲突、插入新节点」结构几乎相同，可以把公共流程抽到 `AbstractFileMerger`。
2. 插入文本里写死的缩进（JSON 的 `",\n    "`、SCR 的 `"  \n   "` 等）改为照抄相邻节点的缩进；XML 新插入的节点目前没有缩进。
3. SCR 插入：IMPORT 传了 `previousSibling`，SUB 传 `null`，两处不一致，建议统一。
4. `BaseModManager` 的 `isLoaded`、索引 map 是公开可变的，`init` 里又自动调用 `load()`，建议收紧可见性并去掉重复入口。
5. `createPak` 用未排序的 `Files.walk`，输出 pak 内文件顺序不稳定，排序后便于对比和复现。
6. 规则配置里的 `scr` 段实际也作用于 XML（schema 里已说明），长期可考虑改名或加别名。
7. JSON 合并目前没有删除检测，也不使用 `markSource` / 合并历史；数组长度不同时整组当冲突处理，可以考虑和 SCR/XML 对齐。

## 真实数据验证（2026-12-14）

### 数据和方法

- 数据：作者上传到 DLTB-Projects release `1.8.1` 的测试包「DLTB 1.8.1 SPM测试包」。游戏文件和 mod 只放在云端临时目录，没有提交到任何仓库。
- 原版：`data0.pak`、`data1.pak`。
- mod（共 24 个，测试包里另有 SuperModMerger 自身的压缩包，没有参与合并）：
  1. `All Guns Infinite Ammo-31-1-3-1774973525.zip`
  2. `All Melee Weapon 4 slot 726 1.7.1 2026-09-22T12-15Z QMZh8ZTtP.zip`
  3. `Ammo Plus (Extended_Plus)-202-1-3-1777845687.rar`
  4. `Arankt super store MB 320 6.4 2026-07-28T11-01Z sqnjen7ax.zip`
  5. `BeastLoader 1084 1.0.0 2026-11-18T13-23Z AnMBRM1I8.zip`
  6. `DLTB Throwing Knife Overhaul V1.05 989 1.05 2026-09-05T21-48Z Ug6zk6M7k.zip`
  7. `ENHANCED_VISUALS-255-1-3-1759511635.rar`
  8. `Fast Takedown 796 1.8.1 2026-12-04T07-54Z kXV2QV3yw.zip`
  9. `Improved loot icon visibility-168-2-0-1775204762.zip`
  10. `Instant Finisher 671 1.7.1.1 2026-11-01T15-37Z H71Ub1tir.zip`
  11. `Manual Weapon Holster (Controller) - DLTB 966 1 2026-08-14T02-24Z oBhdDhG5q.rar`
  12. `More Rain V2 (Dynamic Weather Variant)-308-2-0-1759346534.zip`
  13. `More Special Infetecteds 864 2.0.1 2026-10-27T13-32Z Vd7LZ7yD1.zip`
  14. `MoreFinisherAnimation Assets 1.0.0 1087 1.0.0 2026-11-18T16-02Z Vd7LZ7yP7.zip`
  15. `MoreFinisherAnimation Pak 1.0.0 1087 1.0.0 2026-11-18T16-02Z EKkvjkR3p.zip`
  16. `No More Slow Strafe-83-1-6-1774611620.7z`
  17. `Optimization Game Play 723 1.7.1 2026-09-23T12-01Z SucWmcjp7.zip`
  18. `Screaming zombie-832-1-0-1775726961.zip`
  19. `Unleash The Real Beast 540 3.0.0 2026-11-18T13-43Z ljB4PBU6P.zip`
  20. `Unleash The Real Beast Plugins 3.0.0 540 3.0.0 2026-11-18T14-53Z Ug6zk6MJA.zip`
  21. `VAXIS GORE MOD-16-v-1-6-1764357262.rar`
  22. `VAXIS's Dumber Zombies-95-v-1-2-1766081910.rar`
  23. `VAXIS's Hemorrhage Gore FX v.1.5-293-v1-5-2-1768151030.rar`
  24. `VAXISs Realistic Physics.-474-v-3-2-1760224417.rar`
- 方法：在 Linux 上打出 shaded jar（去掉 `sevenzipjbinding-all-windows` 依赖，见中等第 5 条），用 NORMAL 模式合并全部 24 个 mod，冲突一律选第 2 项；再把输出解包，按语句逐个和原版、各 mod 对比，找丢失和重复。没被这批 mod 覆盖到的问题，另外用真实文件做单点探针：把 MSI 的行为树 XML 当作原版，手改一处当作 mod，跑 `TechlandXmlFileMerger`。
- 整体结果：6.8 秒完成，合并 25 个文件，15 处冲突（都在 `ai_lod_policy_params_default_pc.scr`，VAXIS GORE 和 VAXIS Physics 之间），75 次路径修正，恢复 28 个被删节点。

### 严重问题逐条结论

| 编号 | 结论 | 依据 |
| --- | --- | --- |
| 1 | 真实文件复现 | More Special Infecteds 的 `biter_combat.xml`：在根 `<Sequence>` 前插入一个 `<Selector>`，整段 163 行的 `<Sequence>` 被复制一份，新插入的节点落到文件末尾（结果 330 行，原版 167 行）。这批 mod 的实际合并里只合并到一个 XML（`common_skills.xml`），没有撞上。MSI 的 40 个行为树 XML 里有 287 个无属性兄弟元素（Sequence、Selector 等），影响面大。 |
| 2 | 本批 mod 未触发 | 原版只有 `rmlassets/language.xml` 有文本叶子（252 个），没有 mod 改它。 |
| 3 | 真实文件复现 | MSI 的 `banshee_profile_base.xml` 改一个 `<Param m_Name=… m_Value=…>` 的值、`biter_combat.xml` 改 `Cnd_IsTargetInVehicle` 的 `m_Invert`，结果新旧两行都在。行为树 XML 里有约 2400 个无主键元素，其中 1301 个是 `Param`（`m_Name` 不在优先属性里），建议把 `m_Name` 加进优先属性。 |
| 4 | 本批 mod 未触发 | 11682 个原版脚本里，重复签名有 857 处，但 funCall 和 methodRef 都是 0；主要是 use（822 处）。use 的撞车见下文新问题 3。 |
| 5 | 本批 mod 未触发 | 没有 mod 的改动只差字符串里的空白。 |
| 6 | 本批 mod 未触发 | 这批 mod 只改了 3 个 `.gui`，每个只有一个 mod 改，没进合并流程。 |

### 中等问题确认

- 第 2 条（多 pak 静默覆盖）：DLTB Throwing Knife Overhaul 压缩包里有 `dataSET1/2/3.pak`，内部路径相同，`inventory.scr` 分别是 knife_j / knife_r / knife_n 三种模型。工具静默用了 SET3，没有提示让用户选。
- 第 3 条（按文件名路径修正）：VAXIS Physics 的 `ai/ragdoll/datapresets/*.scr` 被搬到 `ai/datapresets/`，内容和原版该路径的文件一致，这次修正是对的，没发现误搬。
- 第 4 条（语法错误）：用当前语法解析，19 个原版文件有语法错误（`telemetry_events.scr` 491 处、`menu_level_ft_hooks.scr` 221 处，以及 `game_config.scr`、`panel/icons_*.scr` 等），9 个 mod 文件也有（VAXIS 的 `ai_ragdoll_behavior_params.scr` 65 处、天气脚本等）。合并这些文件时用的是错误恢复后的树。
- 第 5 条（Linux 上 7z 初始化）：确认，去掉 Windows 依赖后才能运行。
- 第 7 条（use 值进签名）：合并后的 `inventory.scr` 里，`Item("Bundle_FT_Medicine")` 同时有 `use PickupSounds_Default();` 和 `use PickupSounds_Medkit_Large();`。

### 真实数据里的新问题

1. **函数块块头参数改动 + 恢复策略，物品定义被拼坏**（`inventory.scr`）
   - MSI 把 `Item("Bundle_FT_Medicine", CategoryType_ItemBundle)` 和 `Item("Bundle_FT_ThrowingKnives", …)` 改成 `CategoryType_LootPack`，并把块体换成 `ItemType_LootPack`、去掉 `BundleItems`。
   - 合并结果：块头保留原版的 `CategoryType_ItemBundle`，块体里是 MSI 的 `ItemType_LootPack`，`BundleItems` 又被默认的 RESTORE 策略恢复回来，两条 `use PickupSounds…` 都在，插入处缩进也乱了。
   - 原因是三处叠加：函数块签名不比较块头参数（提交 `a838dc0` 已加了对应的失败测试）、删除默认恢复、use 签名包含参数值（中等第 7 条）。这类「整体改类型」的 mod 改动，结果是一个前后矛盾的物品定义。
2. **重复族里删行，结果既没恢复也没干净删除**（`frame_script_game.scr`，Unleash 之后合并 ENHANCED_VISUALS）
   - ENHANCED_VISUALS 删了两行 `float blur_mask_radial_* = max(f_pp_…, f_game_player_state_starving…)`。
   - 结果里这两行没了（RESTORE 策略本应恢复），后面的成员整体错位（缩进互换，health_critical 的 scale/opacity 顺序互换），`game_decision_sqrt_sqrt * 0.2` / `* 0.1` 这一对出现两次。
   - 这次因为 `max` 重复执行没有副作用，游戏里影响不大，但这是 `FamilyDiff3` / 恢复流程按位置处理出错，换一组数据可能丢掉真正的改动。
3. **同一块里两条一模一样的 use，后一条覆盖前一条**（`lootpools_ft.loot`）
   - 177 个 `LootedObject` 块里，`PermaWorld();` 前后各有一条完全相同的 `use Money_Low (weight = 1.0);`。两条签名相同，`ScrContainerNode.addChild` 只留下后一条。
   - 如果 mod 只改前一条，改动会被当成改后一条，或者丢失。和严重第 4 条同根源。

### 顺带确认没问题的地方

- `sync_actions_finishers_ft.def` 里两个 mod 各加了一个 `ActivateXRay`，但在不同的动作里，结果正确。
- `inputs_keyboard.scr` 合并后的语句数和原版加各 mod 新增正好对上。
- XML 插入节点没有缩进、XML 注释被丢掉（`common_skills.xml`），SCR 插入处有 `"  \n   "` 残留，都只是格式问题，对应整理建议第 2 条。

### 后续建议

- 严重第 1、3 条和上面新问题 1、2 已有真实文件可复现，优先修。改完可以用同一个测试包重跑，对比 `inventory.scr`、`frame_script_game.scr` 和 MSI 的行为树 XML。
- 「已复现」的问题都可以改写成不依赖游戏文件的单元测试；真实数据部分可以用 `RealDataRegressionTest` 覆盖。

## 修复情况（2026-12-14）

严重问题 #1~#6 和真实数据里发现的三个新问题都已修复，见 CHANGELOG 1.7.2-SNAPSHOT。改法写在 [merge-design.md](./merge-design.md) 第 2、4、6、7 节。

### 新增测试（只用手写片段，不含游戏文件）

- `XmlSignatureMergeTest`（9 个）、`ScrRealDataIssuesTest`（15 个）、`JsonInsertMergeTest`（5 个），其中 25 个在修复前的代码上失败，其余 4 个是防止误改的对照用例。
- `ScrBlockHeaderMergeTest` 原先 31 个失败（作者预先写好的块头规格），现在全部通过；原来 `@Ignore` 的 `headerChangeAfterABlockInsertedInTheMiddleOfAFamily` 也已通过并启用。
- `mvn clean test` 只剩 `TechlandSyntaxTest`、`TechlandSimpleTest` 两个失败，它们需要本机安装游戏，修复前就失败。

### 用真实原版文件做的测试 MOD

在原版文件上直接修改做成 MOD（文件只留在云端测试目录，没有提交），修复前后各跑一遍：

| 场景 | 文件 | 修复前 | 修复后 |
| --- | --- | --- | --- |
| 两个 MOD 各改一个语言条目的文本（#2） | `rmlassets/language.xml` | 两处改动都丢 | 正确 |
| 在对象开头新增键，另一个 MOD 改值（#6） | `rmlassets/outpost_config.json` | 新键位置错、JSON 非法 | 正确 |
| 字符串里去掉一个空格（#5） | `scripts/dw_weather_ff.scr` | 正确（单个 MOD 直接采用） | 正确 |
| 两个 MOD 改不同 sub 里的同名方法引用（#4） | `scripts/detectablesconfig.scr` | 正确 | 正确 |
| 两个 MOD 各加一个指令重载 | `characters/animations/config/anim_actions.def` | 内容对，行尾多空格、换行混用 | 正确 |
| 在第三条重复的 import 后面加一行 | `renderloop/scripts/gbuffer_fill.ppfx` | 内容对，行尾多空格、换行混用 | 正确 |
| 两个 MOD 各改同一块里的一条 `use Money_Low` | `scripts/inventory/loot/lootpools_ft.loot` | 新旧两行都在 | 正确 |
| 一个 MOD 改物品块头和块内，另一个改另一个物品块头 | `scripts/inventory/inventory.scr` | 两处块头改动都丢 | 正确 |
| 一个 MOD 改重复声明中的一行，另一个删掉两行（两种顺序） | `scripts/frame_script_game.scr` | 丢行、错位、询问 1 次 | 正确（按 RESTORE 补回） |

原版里没有同一个块内重复的方法引用或宏，所以 #4 的这两种写法只能靠手写片段测试。扫描全部原版脚本时找到 3490 处签名完全相同的兄弟节点（3410 条 `use`、67 条预处理指令、7 条 import、5 个宏、1 个 export），修复前这些节点只剩最后一个参与合并。

### 真实数据回归和 24 个 MOD 重跑

- `RealDataRegressionTest` 对比修复前的结果（22083 个用例）：没有用例从对变错；mods 阶段 2 个、synthetic 阶段 78 个从错变对。测试自带的对比原来按用例名匹配，同名用例会互相顶替，报出 5 个假回归，已改成按出现次序区分。
- 24 个 MOD 重跑：冲突数（15）、成功合并的文件数（25）、补回的节点数（28）都没变。内容上只有两个文件不同，都是预期的修复：`frame_script_game.scr` 不再丢行、错位，`inventory.scr` 保留了 MSI 改的块头类别。另有 9 个文件只是换行统一成 CRLF、去掉了合并时多加的行尾空格。

### 没有改的地方

- 默认删除规则 RESTORE 会补回 MSI 删掉的 `BundleItems` 和 `use PickupSounds_Default()`，这是设计如此。想保留删除，需要在 merge-rules.json 里写 DELETE 规则。
- 中等和低优先级问题（例如一个压缩包里有多个 pak 时只取 dataSET3、Linux 下 7z 依赖）这次没有动。
