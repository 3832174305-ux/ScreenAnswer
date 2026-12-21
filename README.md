# 悬浮窗查题（ScreenAnswer）

Android 原生离线截屏识题 App：在其他应用里点击悬浮球，自动截屏 → 本地 OCR → 本地题库模糊匹配 → 悬浮窗显示答案。

## 环境

- Kotlin，compileSdk / targetSdk 36，minSdk 26
- 纯离线：Manifest 未声明 `INTERNET` 权限
- OCR：ML Kit 中文 bundled 模型（`com.google.mlkit:text-recognition-chinese`），随 APK 打包
- 无 NDK、无 Gradle Wrapper、无二进制资源

## 编译

仓库不含 `gradlew` 与 `gradle-wrapper.jar`。推送代码后 GitHub Actions 会自动：

1. 安装 JDK 17 与 Gradle
2. 执行 `gradle wrapper --gradle-version 8.14`
3. 执行 `./gradlew assembleDebug`
4. 上传 `app-debug` artifact（内含 debug APK）

本地编译（已安装 Android SDK 36 时）：

```bash
gradle wrapper --gradle-version 8.14
./gradlew assembleDebug
```

## 使用

1. 安装并打开 App，授予悬浮窗权限与通知权限
2. 点击“启动悬浮球”，在系统弹窗中允许屏幕共享
3. 切换到任意 App，点击屏幕边缘红色“题”悬浮球（可拖动，松手自动贴边半隐藏）
4. 截屏识别完成后，悬浮窗显示题目、选项（正确项标绿）与答案字母
5. 点击“修改答案”可手动更正，修改永久保存在本机
6. 首页还支持：相册截图识别、粘贴文字查题、导入 CSV 题库

## CSV 题库格式

每行一题，字段用 `|` 分隔：

```text
题型|题干|A|B|C|D|E|答案
单选|中国的首都是？|北京|上海|广州|南京||A
多选|下列哪些属于编程语言？|Java|Python|Kotlin|HTML||ABC
填空|水的化学式是____。|H2O
```

- 题型：`单选` / `多选` / `填空`（也接受 `single` / `multiple` / `blank`）
- 多选题答案连写字母，如 `AC`
- 题干相同的行会覆盖内置题库答案；新题目会追加到本机题库
- 手动修改与 CSV 导入的答案都会永久保存，并覆盖内置答案

内置题库 300 道（单选 / 多选 / 填空各 100），位于 `app/src/main/assets/questions.json`，可直接替换。

## 文件结构（12 个文件）

```text
settings.gradle
build.gradle
gradle.properties
app/build.gradle
app/src/main/AndroidManifest.xml
app/src/main/res/layout/activity_main.xml
app/src/main/java/com/example/screenanswer/MainActivity.kt
app/src/main/java/com/example/screenanswer/CaptureService.kt
app/src/main/java/com/example/screenanswer/QuestionBank.kt
app/src/main/assets/questions.json
.github/workflows/build.yml
README.md
```

## 说明

- Android 14+：已声明 `foregroundServiceType="mediaProjection"` 并申请 `FOREGROUND_SERVICE_MEDIA_PROJECTION`，先启动前台服务再获取 MediaProjection
- Android 13+：运行时申请 `POST_NOTIFICATIONS`
- Android 15+：每次启动都需重新授权屏幕共享
- 部分 App 禁止截屏（返回黑屏）时无法识别，属于系统限制
