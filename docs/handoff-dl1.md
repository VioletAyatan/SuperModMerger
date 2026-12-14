# 交接文档：重复节点 diff3 合并在《消逝的光芒 1》上的验证

本机没有《消逝的光芒 1》（DL1），这份文档列出需要在装有 DL1 的电脑上验证的内容、操作步骤和期望结果。

## 1. 改了什么

只能靠位置区分的兄弟节点称为「重复家族」：

| 文件 | 家族 |
|---|---|
| XML | 签名相同的兄弟元素，例如 `default_levels.xml` 顶层的 30 个 `<level id="1">` |
| SCR | 同名的函数调用（参数个数 > 1 的以第一个参数作为身份） |
| SCR | 函数名和第一个参数都相同的函数块 |

这些家族改用 diff3 合并（实现见 `mergers/FamilyDiff3.kt`、`mergers/RepeatedFamilyAligner.kt`）：

1. 累积结果、当前 MOD 各自与原版做 diff，得到各自改了原版的哪些段；
2. 只有一边改了的段直接采用；
3. 两边都改、且都是等长（n 个换 n 个）的，按位置一一配对，逐节点、逐属性合并；
4. 两边都改了同一段、且有一边数量变了（n 个换 m 个），整段询问用户，选哪边就是哪边的整段；
5. 两边在同一位置新增：内容相同只保留一个，不同都保留（先合并的在前）；
6. 纯删除走 `merge-rules.json` 的删除规则（XML 也一样，默认 RESTORE 补回）；
7. 数量没变、但 diff 认为有增删时（例如值整体后移一位），按位置理解为原地修改。

另外 XML 现在也支持删除检测，规则与 SCR 共用（字段说明见 `../src/main/resources/schemas/merge-rules.schema.json`）。

## 2. 需要确认的问题

1. **`default_levels.xml` 里 30 个 `<level id="1">` 是不是按位置表示第 1~30 级？**
   如果是，MOD 一般只会改值或在末尾追加，不会在中间插入；第 7 条规则正好覆盖「改值」的情况。
   请记录：每个 `<level>` 里有哪些子元素、哪些值随等级变化。
2. **DL1 里还有哪些文件有重复家族？** 用第 3.2 节的脚本列出来，挑几个有代表性的手工构造 MOD 测试。
3. **常见 DL1 MOD 改这些文件的方式**：只改值？在末尾加等级？整段重写？这决定第 4 条「整段询问」在实际使用中出现得多不多。

## 3. 验证步骤

### 3.1 构建和单元测试

```bash
mvn clean test
```

期望：除下面这些已知失败外全部通过。

- `ScrMergeIssuesTest` 的 3 个（冲突来源显示，与本次改动无关，dev 上原本就失败）；
- `TechlandSyntaxTest` 的 3 个（依赖作者本机的文件路径）。

### 3.2 列出 DL1 中的重复家族

在 DL1 的 `DW/Data0.pak`（或对应的原版 pak）上运行，Python 3：

```python
import zipfile, re, collections, sys

PAK = sys.argv[1]  # 例如 D:/SteamLibrary/steamapps/common/Dying Light/DW/Data0.pak
ID_ATTRS = ["id", "uid", "name", "key", "Name", "type", "property_id", "class", "n"]
with zipfile.ZipFile(PAK) as z:
    for name in z.namelist():
        if not name.lower().endswith(".xml"):
            continue
        text = z.read(name).decode("utf-8", "replace")
        # 只做粗略统计：同一行缩进相同、签名相同的开始标签
        counts = collections.Counter()
        for indent, tag, attrs in re.findall(r'^([ \t]*)<([A-Za-z_][\w.]*)([^>]*)>', text, re.M):
            pairs = dict(re.findall(r'([\w.:]+)\s*=\s*"([^"]*)"', attrs))
            key = next((f"{a}={pairs[a]}" for a in ID_ATTRS if a in pairs), None)
            if key:
                counts[(len(indent), tag, key)] += 1
        repeated = {k: v for k, v in counts.items() if v > 1}
        if repeated:
            print(name, sorted(repeated.items(), key=lambda kv: -kv[1])[:5])
```

把输出贴回 issue，方便判断要重点测哪些文件。

### 3.3 真实数据回归

`src/test/java/ankol/mod/merger/RealDataRegressionTest.kt` 会对指定的原版目录跑三组检查，结果写成 JSONL：

| 阶段 | 做什么 | 期望 |
|---|---|---|
| identity | 每个可合并文件与自身合并 | 结果与原文完全相同 |
| mods | 原版 + 单个真实 MOD | 结果与 MOD 原文一致（忽略空白） |
| synthetic | 从原版 SCR 自动构造多 MOD 场景 | 不出现异常；失败的样本可以人工查看 |

运行方式（`probe.mods` 下每个子目录是一个解压后的 MOD，目录结构与 pak 内相同）：

```bash
mvn test -Dtest=RealDataRegressionTest -Dprobe.game="<DL1 原版 pak 所在目录>" -Dprobe.mods="<解压后的 MOD 目录>" -Dprobe.out="<输出目录>"
```

注意：`BaseModManager` 按文件名 `data0.pak`、`data1.pak`、`databt.mpak` 打开原版 pak。Windows 文件名不区分大小写，DL1 的 `Data0.pak` 可以直接识别；
在 Linux 上需要先改成小写的文件名。日志里如果显示索引到 0 个文件，就是这里没对上。

建议同时用改动前的提交（`2b58beb`）跑一遍做对比：只要求**没有从「对」变成「错」的用例**。

### 3.4 手工场景（DL1 的 `default_levels.xml`）

各构造两个 MOD（在原版基础上改），按顺序合并：

| # | MOD 1 | MOD 2 | 期望结果 |
|---|---|---|---|
| 1 | 改第 5 级的某个值 | 改第 20 级的某个值 | 两处都生效，不询问 |
| 2 | 改第 5 级的值 A | 改第 5 级的值 B | 两处都生效，不询问 |
| 3 | 改第 5 级的值 A | 改第 5 级的同一个值 | 询问一次 |
| 4 | 在末尾追加第 31 级 | 改第 20 级 | 两处都生效 |
| 5 | 在末尾追加第 31 级 | 在末尾追加另一个第 31 级 | 两个都保留（MOD 1 的在前） |
| 6 | 在第 10 级后插入一级 | 改第 20 级 | 两处都生效，第 20 级的修改落在原来的第 20 级上 |
| 7 | 删掉第 30 级 | 改第 20 级 | 默认规则下第 30 级被补回；`merge-rules.json` 加 XML 的 DELETE 规则后被删除 |
| 8 | 在第 10 级后插入一级并改第 11 级 | 改第 11 级 | 整段询问一次 |

## 4. 已知限制

- 两个 MOD 在原版没有的位置各自新增了「几乎一样」的节点时（例如 MOD 2 基于 MOD 1 又改了一个值），会两个都保留，不会询问；
- XML 合并的其他已知问题不在本次范围内：带子元素的元素自身属性不参与比较、叶子节点的文本内容不参与比较、
  文件开头新增的顶层元素会插进最后一个元素里。
