# Project Context

这是一个游戏模组合并工具项目，适用的游戏是Techland研发的《消逝的光芒2》和《消逝的光芒 困兽》，采用kotlin语言开发。

开发过程中请遵守下列原则：

- 对于大型功能改动，先生成计划。交由开发者审核确定后才进行后续开发，不要直接改动代码。
- 对于一些描述不清楚或者功能不确定的地方，先提出自己的问题询问开发者得到详细信息，不要自己猜测。

## 编译指令

- native-image编译 `mvn clean package -Pnative -DskipTests`
- 编译代码 `mvn clean compile -DskipTests`
- 运行测试 `mvn clean test`（带 `clean`，否则 `target/` 里残留的旧测试类也会被执行）

## 编程规范

适用于 AI 助手和人工提交的 PR。修改已有代码时以周边代码的现有写法为准，新代码按下面的规范写。

### 注释与文档

- 注释、KDoc 统一使用**中文**。字符串、日志、异常信息不受此限。
- 注释只描述代码做什么、有什么约束，不写「本次改了什么、为什么改」这类变更记录，这些写进提交说明。
- 公开类型和方法写 KDoc：一句说明，每个参数一行 `@param`，有返回值写 `@return`，会抛异常写 `@throws`。参数的特殊取值（null、空集合表示什么）写进对应的 `@param`。
- KDoc 不写单行形式，一律展开成多行：

  ```kotlin
  // 错误
  /** 用户信息 */
  // 正确
  /**
   * 用户信息
   */
  ```

- 改代码时保留原有注释，只修正因代码变化而失真的部分。TODO 写成 `// TODO: 具体要做什么`。

### Kotlin 写法

- 函数一律使用块函数体，不用表达式函数体（`fun f() = ...`）；属性访问器同理。改写时返回类型与原来推断的一致。
- `if` 分支即使只有一条语句也写花括号并换行，包括卫语句（`if (x) return`）和当值用的 `if` 表达式。`when` 的 `条件 -> 表达式` 分支和 `?: return`、`?: continue` 不受此限。
- lambda 参数是项目或第三方类型时写明类型：`nodes.sortedBy { node: XmlNode -> node.startTokenIndex }`；`Int`、`String`、集合等标准库类型可以用 `it`。
- 容器类型（List、Set、Map、Array）不声明为可空，默认值给空容器。
- 不使用 `Optional`。
- 一个文件只放一个顶层类（class / interface / object / enum），只被一个类使用的辅助类型写成嵌套类。
- 只在本模块内使用的类型和函数用 `internal`；公开 API 暴露的类型不能是 `internal`，以编译器结果为准。
- 日志统一用 `tools/KtExtensions.kt` 中的 `logger()`：类里写 `private val log = logger()`，伴生对象里写 `logger<外层类>()`。
- 异常类放在 `exception` 包，以 `Exception` 结尾。
- 面向用户的控制台文字走 `Localizations.t(...)`，新增的文案键要同时加到 `src/main/resources/i18n/` 下的四个 `message*.properties` 中。
- 命名用英文单词表达用途；布尔值用 `is/has/can/should` 开头或用形容词；带单位的量把单位写进名字（`timeoutMs`）。

### 合并逻辑

改动合并器（`mergers/`）前先读 [docs/merge-design.md](docs/merge-design.md)，并遵守：

- 节点签名只用来识别「是哪个节点」，不能包含会被 MOD 修改的值（例如变量赋值的值），否则一次修改会被当成删除加新增。
- 只能靠位置区分的兄弟节点（签名重复的家族）交给 `RepeatedFamilyAligner` / `FamilyDiff3` 处理，不要再按下标生成键。新增一类需要对齐的节点时，在 `ScrRepeatedNodeAligner` 或 XML 合并器的家族划分里加入。
- 删除记录、内容来源记录（`MergedHistory`）以节点完整路径为键，不能以内容（例如「函数名 + 参数」）为键。
- 冲突提示中累积侧的 MOD 名取自 `MergedHistory.sourceOf`；采用了某个 MOD 的内容后要用 `markSource` 更新。
- 合并结果通过 `TokenStreamRewriter` 在累积结果原文上改写，不要重新生成整个文件。
- 修改 `merge-rules.json` 的结构时，同步更新 `merge-rules.schema.json`（字段说明写在 schema 里）和 `MergeRulesConfig`。
- 新增需要打包进原生镜像的资源文件或反射用到的类时，同步更新 `src/main/resources/META-INF/native-image/reachability-metadata.json`（资源按 glob 匹配，例如改了扩展名要一起改），并用 native-image 编译验证。

### 测试

- 修 bug 先写能复现的测试，新功能要有对应的测试；合并器的测试参照 `mergers/scr`、`mergers/xml` 下现有测试的写法，在内存中构造原版 pak 和 MOD 内容，按 `FileMergerEngine` 的顺序合并。
- 提交前 `mvn clean test` 必须全部通过；不要把已有的失败测试当成「与本次无关」留着不管。
- 修改已有测试的期望值时，要在 PR 或提交说明中逐条写明原因。
- 改动合并逻辑时，用 `RealDataRegressionTest` 在真实游戏数据上和改动前的提交对比（参数见该类的 KDoc），要求没有用例从通过变成不通过。
- 依赖本机文件路径的测试要用 `Assume` 跳过，不能在别人的机器上直接失败。

### 提交与 PR

- 提交说明用中文，第一行概括改动，正文按改动分条详细描述。
- 面向用户的改动在 `CHANGELOG.md` 当前版本（`-SNAPSHOT`）下加一条。
- 一个 PR 只做一件事，格式调整、重命名等与功能无关的改动单独提交。
- 新增第三方依赖需先与开发者确认，并在 `pom.xml` 的 `dependencyManagement` 中统一管理版本。
