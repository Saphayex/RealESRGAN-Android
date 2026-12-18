# 构建和校验

本项目使用 Android Java API 和 JNI，不依赖 WebView、服务端或 Gradle 插件。下面的脚本以 Linux x86_64 为构建主机。

## 依赖

- JDK 21（云端验证 21.0.13.1），Python 3、CMake 3.31.10、Ninja、flock。
- Android SDK Platform 37、Build Tools 37.0.0（aapt2、d8、apksigner、zipalign）、NDK r27c（27.2.12479018）。
- [Tencent/ncnn 20250503 Android Vulkan 预编译包](https://github.com/Tencent/ncnn/releases/tag/20250503)。选择 `ncnn-20250503-android-vulkan.zip`，SHA-256 为 `4b54cd11094dae1371c59fb202dfd92d22962ffaef04317bdf99b12c09f44ed3`。解压根目录应直接包含 `arm64-v8a`、`x86_64` 等子目录。
- 官方模型已经随应用资产提供。来源、许可和 SHA-256 在 `app/src/main/assets/notices/`。

云端已有 `deps/env.sh` 时，脚本自动载入；它不属于交付源码。其他机器配置 `JAVA_HOME`、`ANDROID_HOME`、`ANDROID_NDK_HOME` 和 `ESR_NCNN_ROOT`，并将 CMake、Ninja、Python 和 flock 加入 PATH。可通过 `BUILD_TOOLS` 或 `ANDROID_JAR` 指向独立 SDK 目录。

```bash
./build.sh             # arm64-v8a：iQOO Neo10 Pro+ 安装包
./build.sh x86_64      # x86_64：仅用于模拟器 QA
./build.sh all         # 顺序构建两个独立 APK
```

输出在 `dist/`。最高只编译这一个应用，构建不会安装 APK 或尝试连接手机，不会自动联网下载依赖。首次构建自动生成一套本地签名密钥。要保留可覆盖安装的版本更新，维护者需要安全保留同一签名；不要将私钥和口令加入源码、日志或普通交付包。在独立机器生成新密钥的构建不可直接覆盖此前不同签名的版本。可用 `ESR_SIGNING_DIR` 指定受控的签名目录。

每个 APK 旁有 SHA-256、证书核验、清单及模型校验记录。脚本核查没有 APK 权限声明，ELF 所有 LOAD 段为 16 KiB 兼容、ZIP 内未压缩的 JNI 库在 16 KiB 边界、官方模型资产的内容哈希一致。签名及静态检查通过不等于已在零售真机验证 Vulkan 性能。

重建可保留临时 APK 阶段文件（`ESR_KEEP_WORK=1`）；默认仅保留持久的 CMake 缓存、已验证 APK、诊断和校验报告。源码压缩包不应包含 `deps/`、`build/` 或 `dist/`。
