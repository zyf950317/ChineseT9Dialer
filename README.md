# 中文 T9 拨号器扩展（LSPosed）

目标应用：`com.android.dialer`、`com.google.android.dialer`（Google 分支仍待重新验证）  
分析基准：用户提供的 `电话-2900000-23.0.apk`  
模块版本：0.1.0（实验性源码）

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
3. Google Dialer 分支仍使用此前分析得到的混淆类名，尚未在当前 Google Dialer APK 上重新确认 Hook 链路，不能视为已支持。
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
