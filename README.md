# 中文 T9 拨号器扩展（LSPosed）

目标应用：`com.android.dialer`、`com.google.android.dialer`  
分析基准：AOSP Dialer 470-12.3.7.0；Google Dialer `247.0.1016877637`  
模块版本：0.1.0（v13 实验性源码；尚未在设备上验证）

## v13 Google Dialer 修正

本版本基于 v11，针对 `247.0.1016877637` 的 APK 结构和 `LSPosed_20261217_202052.zip` 日志进行修改：

- 保留已验证的 `tkx.f(String, String, Context)` 中文匹配 Hook 和 `aeqm.j(Context, String)` 索引扩展。
- 修复评分 Hook 被诊断用 `ThreadLocal` 限制的问题：现在对所有 T9 查询执行中文候选评分，不再只对少数临时追踪查询生效。
- 自定义评分按匹配类型分级：全拼 `0`、首字母 `1`、全拼/首字母混合 `2`，保留 Google 原生非负评分。
- 本次日志证明 `99` 已在 `tkx.f` 中匹配到王圳，生成前缀 `992632`，且评分 Hook 将原生 `-1` 改为 `1`；但最终列表仍未显示，v13 将 `99` 加入结果链路追踪，以便定位评分后的过滤/分组环节。
- 修正 Google 候选生成的 64 项上限问题：先遍历所有 ICU/多音字读音的全拼和首字母，再加入独立受限的音节项和混合组合，避免普通姓名组合先占满候选预算而挤掉多音字读音。
- Google 分支继续复用 AOSP 的 `ChineseT9Hook.makePinyinVariants()` 和 `pinyin-data.txt`；日志已确认 Google 进程成功加载 44,440 条单字读音数据。
- 高亮查询映射不再因并发的中间数字前缀（例如 `9` 与 `99`）而整表清空；同时扩展 TextView 的 `setText(CharSequence, …)` 重载覆盖，并增加王圳高亮诊断日志。
- 原预期的 Google enhanced formatter 类在本次运行日志中未能通过 ClassLoader 加载；新增 `TextView.setText` 末端高亮 Hook，并使高亮拼音匹配不再依赖 AOSP 的 `SmartDialPrefix` 方法。

**注意：** 本版是实验性源码修正和诊断版本。当前环境没有 Android SDK/Gradle，未完成 Gradle 编译，也没有在手机上验证 `99` 的最终结果列表、高亮显示及多音字检索；请先通过 GitHub Actions 构建成功后再安装测试。

## 目前实现方式

Hook：
`com.android.dialer.smartdial.util.SmartDialPrefix.generateNamePrefixes(Context, String)`

原方法负责生成联系人姓名的 Smart Dial 索引前缀。Hook 在原方法执行后，使用 Android ICU 将中文姓名转成拼音，并调用原方法本身（通过 `XposedBridge.invokeOriginalMethod`，避免再次触发 Hook）生成拼音索引，然后合并回原返回值。

候选形式：
- 全拼：张三 -> `zhangsan`
- 首字母：张三 -> `zs`
- 带空格拼音：张三 -> `zhang san`
- 多音字候选：保留 Android ICU 默认读音，并从随模块打包的 `pinyin-data` 单字数据中加入该汉字的其他读音；不再限制为姓氏首字，也不再依赖手写的少量姓氏白名单。

## 多音字数据与实现

当前版本随 APK 打包 `app/src/main/assets/pinyin-data.txt`，来源于 [mozillazg/pinyin-data](https://github.com/mozillazg/pinyin-data)，数据仓库采用 MIT 许可证；许可证文本和来源说明见项目根目录 `PINYIN-DATA-LICENSE.txt`。

运行时首次遇到中文联系人时，模块通过自身包名创建模块 Context，读取并缓存单字拼音表。每个汉字先保留 ICU 当前读音，再追加数据文件中的其他读音；搜索索引生成和高亮字符映射调用同一候选函数，避免搜索命中一个读音、高亮却按另一个读音映射。

本阶段完成的是**单字多音候选**。它能覆盖“单”读 `shàn`、“行”读 `háng` 等数据文件列出的读音，但尚未根据完整词组上下文自动判断唯一正确读音。例如“重庆”“银行”这类词组的语境优先级，需要下一阶段整合 phrase-pinyin-data 词组数据后实现。为控制索引规模，组合候选仍设有尝试次数和输出数量上限，因此极端长姓名或连续多音字姓名可能不会枚举全部组合。

原拨号器继续负责将拉丁字母/数字转换成 T9 键位，因此理论上可同时支持：
- `zhangsan`
- `zs`
- `94264726`（zhangsan 对应的标准 T9 数字）
- `942` 等前缀数字查询
- 原有英文和电话号码查询

## 重要限制

1. 这是针对该 APK 结构的实验性 Hook 源码，不是已验证可安装的成品 APK。
2. 多音字采用“保留 ICU 默认读音 + 增加单字数据文件中的其他读音”的策略，支持姓名任意位置的多音字候选；当前尚未整合词组上下文读音。
3. Google Dialer 分支仍使用此前分析得到的混淆类名；本次日志证明匹配和评分 Hook 已运行，但 `99` 的最终列表阶段尚未定位完成，不能视为完整支持。
4. 本次运行环境没有 Android SDK/Gradle 构建环境，无法在这里可靠产出已编译 APK。请不要把源码 ZIP 当成可安装模块。
5. `generateNamePrefixes` 的方法签名已从用户提供的 APK DEX 方法表中确认；实际运行仍需在目标 ROM/拨号器上验证索引更新、查询命中及性能。

## 构建

需要 Android Studio 或安装 Android SDK + Gradle 8.9 及兼容 JDK。
在项目目录执行：

```bash
gradle :app:assembleDebug
```

模块 APK 输出位置：

`app/build/outputs/apk/debug/app-debug.apk`

依赖：
- Android Gradle Plugin 8.7.3
- Xposed API 82（编译时依赖需在 app/build.gradle 中添加 compileOnly `de.robv.android.xposed:api:82`）

Xposed API 以 `compileOnly` 方式声明，不会被打包进模块 APK。

本模块仍使用旧版 Xposed API 82。建议作用域通过 Manifest 的 `xposedscope` 元数据声明，同时保留 `META-INF/xposed/scope.list`；推荐应用为 `com.android.dialer` 和 `com.google.android.dialer`。LSPosed 中仍需由用户确认/启用作用域。


## v13 mixed-prefix fix

Mixed full-pinyin/initials candidates now have an independent budget and are not blocked when full/initials variants exceed the general variant threshold. Added targeted diagnostics for Shenzhen mixed query 74369.


## v14 progressive-index fix

Google Dialer's candidate lookup can reject a contact before the custom matcher is called if the requested digit prefix is not present as an independent index token. The name index now adds dollar-encoded progressive prefixes (up to 24 digits per variant, with a 1024 unique-prefix budget) alongside complete T9 variants. This specifically targets disappearing results after additional digits, including 7436 -> 74369 and 38482 -> 3848264. Added index diagnostics for Shenzhen, Fuhuang, and Wang Zhen, and expanded result-pipeline trace queries.


## v15 Google Dialer scoring consistency

- The Google Dialer custom Chinese-T9 score is now applied whenever the custom scorer recognizes a Han contact/query pair, even if Google's native score is non-negative.
- Custom tiers remain: full pinyin (0), initials (1), mixed full/initials (2).
- Non-Han contacts and Chinese contacts without a custom T9 hit retain Google's native score.
- Added `NO-CUSTOM-HIT` diagnostics to distinguish a score invocation with no custom candidate from a missing score invocation.
- This is a source-level change; build and device validation are still required.


## v16 result-consumer diagnostics

- Extend result-list tracking beyond 王圳 to 深圳, 父皇, and 嘉业物业.
- Trace `aipz.get()` reads for these contacts, then follow the exact list identity through `tgd.apply` and `xkx.aE`.
- This addresses a diagnostic blind spot: previous hooks tracked Shenzhen in some list-return paths but only set the consumer marker when an item contained 王圳.
- No speculative cache-clearing behavior is introduced. The new logs should establish whether results are transformed, consumed, or omitted after the list is built.
