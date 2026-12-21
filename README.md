# 悬浮窗查题（ScreenAnswer）

Android 原生悬浮窗截屏识题 App：截屏 → 本地 OCR → 本地规则快匹配 → 本地 GGUF LLM 思考兜底 → 可选 OpenAI 兼容 API。App 不内置题库，也不在 APK 中内置大模型；首次安装题库为空。

## 版本与下载

- 包名（固定）：`com.example.screenanswer`
- 本版：`versionName 1.3.0` / `versionCode 4`
- 只支持 `arm64-v8a`，最低 Android 8.0（API 26）
- GitHub Release：https://github.com/3832174305-ux/ScreenAnswer/releases/tag/v1.3.0
- APK 资产：`ScreenAnswer-1.3.0-arm64.apk`
- 模型资产：`qwen2.5-1.5b-instruct-q4_k_m.gguf`

模型不会塞进 APK，需单独下载或导入：

- 文件名：`qwen2.5-1.5b-instruct-q4_k_m.gguf`
- 实际大小：`1,117,320,736` 字节，约 1.04 GiB（1.12 GB），小于 GitHub 单文件 2GB 限制
- SHA-256：`6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e`
- 内存建议：设备至少 3GB RAM，4GB 以上更稳妥；推理使用 CPU、4 线程、2048 上下文
- 直接下载：https://github.com/3832174305-ux/ScreenAnswer/releases/download/v1.3.0/qwen2.5-1.5b-instruct-q4_k_m.gguf

## 固定签名与覆盖安装

- keystore：`keystore/screenanswer.jks`
- alias：`androiddebugkey`
- store/key password：`android`
- 证书 SHA-256：`C8:73:DD:21:32:6A:9C:BB:E6:8E:50:4A:D7:74:86:11:B7:F5:DD:52:23:21:94:43:CE:F0:15:2D:17:DC:CC:A4`
- 与上一版使用同一证书和包名，`versionCode` 已递增，可直接覆盖安装；已导入题库和修改过的答案会保留。
- 后续版本不要更换包名、keystore、alias，并继续递增 `versionCode` 与 `versionName`。

## 三层答题架构

1. **本地规则快匹配**
   - 清理时间、页码、状态栏、题型分值、“下列选项”“教师批阅”“正确答案”“AI讲解”等 OCR 噪声。
   - 拆分 A～E 选项以及 ①②③④⑤ 组合项；支持选项乱序和同一行多个选项。
   - 对题干、选项、答案和关键词做多路召回与交叉评分，只有高置信且答案能重新映射到当前屏幕选项时才直接返回。
2. **内置本地 LLM 思考兜底**
   - 使用官方 llama.cpp + 自建 JNI，直接加载 GGUF；模型按路径缓存，并使用 GGUF 自带聊天模板。
   - 仅规则未命中或低置信时调用；输入只包含清洗后的当前题干、当前选项和 Top 12 候选题，不塞入整个题库。
   - Prompt 禁止编造、禁止照抄候选题原答案字母，要求理解问法并按当前屏幕选项文字重新映射。
   - 模型必须严格输出 `matched / bank_id / answer_letter / answer_text / confidence / reason` JSON 字段。
   - 后台线程执行，界面显示“思考中…”，28 秒超时，悬浮面板和主界面都可取消；失败回退为未匹配或 Top 2 候选。
3. **可选 OpenAI 兼容 API**
   - 默认关闭，只有本地推理失败且用户显式开启后才调用；本地模型明确返回 `matched=false` 时不会继续请求 API。
   - 仅允许 HTTPS，默认地址 `https://api.openai.com/v1`，默认模型 `gpt-4o-mini`，可在设置页修改。

所有模型/API 结果都会校验：`bank_id` 必须在本次召回候选中，置信度必须在 0.5～1.0，题型必须匹配；选择题字母必须存在于当前屏幕且答案文字一致，填空题必须有与候选题一致的文字答案。每次查题都会清空旧结果并生成新的 `requestId`，不复用上次答案。

## 首次使用

1. 安装 APK 并打开 App，授予悬浮窗和通知权限。
2. 在首页“导入题库（CSV / TXT）”选择题库；可搜索、删除、清空和逐题改答案。
3. 点击“从 GitHub Release / HTTPS 下载模型”，保留默认 Release 地址并开始下载；也可以点“导入本地模型（GGUF）”选择已下载文件。
4. 模型复制或下载到 App 私有目录 `files/models/`；删除模型不会影响题库。
5. 点击“启动悬浮球”并允许屏幕共享，切换到其他 App 后点击右侧相机圆钮。
6. 底部面板原地显示答案或候选；思考时右上角“取消”可终止。本次结果关闭后不会被重新用于下一题。
7. 面板支持拖动、折叠、右下角缩放和关闭；长按悬浮球可重新打开或关闭面板。

默认完全离线。Manifest 中的 `INTERNET` 权限只用于用户主动下载模型，或用户显式开启 API 后的请求；规则匹配、OCR 和本地 GGUF 推理不需要网络。

## 题库格式

每行一题，推荐 `|` 分隔（也支持 Tab、逗号）：

```text
题型|题干|A|B|C|D|E|答案|关键词
单选|示例题干文本|选项甲|选项乙|选项丙|选项丁||A|考点关键词
多选|示例多选题干|选项甲|选项乙|选项丙|选项丁||AC|考点关键词
填空|示例填空题干____。|示例答案文本|考点关键词
```

- 题型：`单选` / `多选` / `填空`（也接受 `single` / `multiple` / `blank`）
- 答案字母按题库当前选项顺序填写，答题时会按文字重新映射到屏幕选项。
- 最后一列“关键词/考点”可选；也支持带表头的 CSV（`题型,题干,A,B,C,D,E,答案,关键词`）。
- 重新导入时题干相同的题会覆盖原答案与选项，新题追加。
- 数据保存在 App 私有目录 `files/questions.json`，覆盖升级不会清空。

## 编译

环境：JDK 17、Android SDK 36、Build Tools 36.0.0、NDK `29.0.13113456`、CMake `3.31.6`。llama.cpp 源码位于 `app/llama/`，只编译 `arm64-v8a`。

仓库不含 `gradlew` 与 `gradle-wrapper.jar`，首次生成 Wrapper：

```bash
gradle wrapper --gradle-version 8.14
./gradlew assembleDebug
```

GitHub Actions 会自动安装上述 SDK/NDK/CMake，生成 Wrapper，执行构建并上传 APK artifact。

## 文件结构

```text
app/build.gradle
app/llama/                         # llama.cpp / ggml 源码与许可证
app/src/main/cpp/                  # CMake 与 llama.cpp JNI
app/src/main/AndroidManifest.xml
app/src/main/java/com/example/screenanswer/MainActivity.kt
app/src/main/java/com/example/screenanswer/CaptureService.kt
app/src/main/java/com/example/screenanswer/QuestionBank.kt
app/src/main/java/com/example/screenanswer/AnswerEngine.kt
app/src/main/java/com/example/screenanswer/ModelManager.kt
app/src/main/java/com/example/screenanswer/LlamaEngine.kt
keystore/screenanswer.jks
.github/workflows/build.yml
```

## 截屏实现与验证边界

- MediaProjection + VirtualDisplay + ImageReader 在授权周期内持续复用；每次点击只抓一帧并关闭 Image，独立 HandlerThread，`maxImages=2`。
- 抓帧前隐藏悬浮球和答案面板，避免 OCR 识别自身 UI。
- Android 14+ 已声明 `foregroundServiceType="mediaProjection"`。
- 禁止截屏的 App 返回黑屏时无法识别，属于系统限制。
- 当前构建环境没有 Android 真机或模拟器；编译、签名、版本和原生库打包可自动核验，真实设备上的模型加载、推理耗时与悬浮窗交互仍需实机复核。
