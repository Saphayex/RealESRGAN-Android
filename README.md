# Real‑ESRGAN 本地超分

面向 Android arm64（项目的目标机型为 iQOO Neo10 Pro+）。应用不需要网络做推理，模型与授权信息随 APK 安装。照片不上传。系统文件选择器仍可能显示第三方云盘，离线时选择已经保存在手机上的文件即可。系统相册若开启云备份，可能自行同步导出的结果。

## 怎么用
1. 选一张或多张图片，选择「照片」或「动漫」、2× 或 4×；同一批使用同一组参数。
2. 建议先选自动模式；若系统的 Vulkan 驱动不可用或工作不稳定，可选 CPU 兼容模式。界面显示实际后端，而不是预设一个 GPU 状态。
3. 开始批量处理中，每张单独显示进度和结果；失败不覆盖原图、不阻断后面的图片。取消保留已经保存的结果，未提交的不发布。请保持应用前台。
4. 结果保存在系统相册的 Pictures/RealESRGAN。带透明度的图片用 PNG，不透明图片用高质量 JPEG。点击已经完成的条目可切换查看原图与处理结果并缩放。

**1.0.1 进度面板：**运行时显示当前阶段、批次已耗时、当前图片处理块数和本应用 CPU 使用率。CPU 为按应用可用逻辑核心归一的进程采样值（大约每秒刷新），不是整机用量。Vulkan 下显示真实后端，但不伪造 GPU 占用率。

照片 4× 使用官方 Real‑ESRGAN x4plus；2× 使用该模型的 4× 推理并缩至 2×。动漫使用官方 animevideov3 的两种图，2× 与 4× 共用权重，2× 图在末端降采样。它能生成更自然的细节，但不会还原已经丢失的真实文字、面部或纹理；适合保留原件并对照。

成图像素数等于原图的倍率平方；4× 是 16 倍像素。应用依据目标尺寸和当前内存判断是否能安全处理，太大时会拒绝而不是偷偷降低分辨率。先试 2× 或把输入裁成较小部分。暂不承诺锁屏或系统清后台后继续处理；记录不作为持久化任务。GIF 等动画不处理。

## 源码与重建
- app/src/main：原生 Java UI、批量队列、IO、JNI 和打包的模型，模型来源、校验和与许可见 assets/notices。
- build.sh：构建入口。需要 JDK 21、Android SDK 37/Build Tools 37.0.0、NDK r27c、CMake、Ninja、官方 ncnn 20250503 Android Vulkan 静态库。配置 JAVA_HOME、ANDROID_HOME、ANDROID_NDK_HOME、ESR_NCNN_ROOT 后运行 bash build.sh arm64-v8a。构建脚本在未提供签名密钥时生成本地签名，密钥和密码均不在交付源码中。自己重建的不同签名不能覆盖安装现有版本。
- tests：开发验收脚本与小图，非生产应用入口。

该项目以 [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN)、[官方 ncnn 移植](https://github.com/xinntao/Real-ESRGAN-ncnn-vulkan) 及 [ncnn](https://github.com/Tencent/ncnn) 为基础。关于实际测试、机型与后端，参见随交付的验收说明。

The source distribution also includes the Android NDK r27c distribution notices under licenses/ for the statically linked toolchain components.
