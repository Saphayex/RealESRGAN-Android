# 隔离模拟器验收

这些文件仅为开发验收使用。QA APK 与被测 APK 匹配签名，以 Android Instrumentation 调用安装后的生产类；QA 资源/代码不进入发布 APK，不随交付发布签名私钥。

- `bash tests/emu/build-qa.sh <QA APK 输出路径>`：用和生产 APK 一样的环境、签名构建 QA APK。
- `bash tests/emu/start-local.sh` 仅使用独立软件模拟器（Android 29 x86_64，私有 ADB 5049，emulator-5580）；`state/qa-go` 存在后运行 `run-app.sh`。脚本会清空这个专用模拟器上的本项目数据，然后关闭模拟器的网络。**请勿在个人设备运行。**
- `ESR_QA_SUITES="quick core ui photo tile"` 可选套件，默认 `core ui photo tile`。轮次路径在 `state/qa-output.txt`。飞行模式、Wi-Fi/移动网络开关和IPv4/IPv6 无路由探针均记录；如模拟器网络状态无法证实，可用 `ESR_QA_REQUIRE_OFFLINE=0` 继续一般功能测试，但本轮绝不能标为断网验证。

| 套件 | 验证范围 |
| --- | --- |
| tiny | 可选最短诊断，9×7、单 tile、强制 CPU 真推理，测试小于十像素 padding 的反射边界；不等同完整批处理 |
| photo-tiny | 可选慢模拟器后备，仅验证照片 ×4/×2 在 9×7 单 tile 上的真实 CPU 推理，分别输出 36×28 和 18×14；不代替 71×53 或跨片质量测量 |
| quick | 独立安装 APK 无 INTERNET，EXIF 6 四角色块方向，不完整 PNG 报错，16MP 图片 ×4 内存预算拒绝 |
| core | 无 Vulkan 的模拟器能报告自动回退 CPU；真实批处理遇到坏图后两张仍成功，透明 PNG 与 JPEG 导出分辨率/MIME/发布状态，源文件哈希不变；分块工作中取消后新任务成功；动漫 ×2、×4 真推理 PNG |
| ui | 无网启动原生活动，实际点击真实结果行、等待原图/超分图预览，保留首页与弹窗截图。输入由脚本生成，不等同对系统文件选择器授权流程的端到端验收，也不测试触摸手势或横竖屏状态 |
| photo | 两种照片倍率均真实调用权重推理；×2 与官方原版只提供 ×4 的照片模型有意不同，是本项目自己对 ×4 模型输出降采样 |
| tile | 277×193 合成斜线/渐变跨缝测试，包含右/下非整 tile；生产进度也应存在超过一个 tile；像素对照须另外将 PNG 和相应参考 PNG 比较 |

单次记录包含 APK 哈希、模拟器 API/ABI、断网状态、首次启动、测试逐项日志、各套件后的进程内存快照、截图和无损 PNG。时序字段是软件模拟器内虚拟时间，不能视为手机性能。相似度工具 `compare-pixels.py` 比较解码 RGB（非压缩文件哈希），支持区分 tile 边缘与非边缘误差；无需把 CPU 与不同驱动 GPU 的量化差异说成逐像素等同。

此方案不能替代 Snapdragon 8 Elite / Adreno 830 实机验证，不能证明 OriginOS 7、16 KiB 页环境、GPU 帧时、电量和大批量压力测试已通过。APK/ELF 16 KiB 对齐另由构建检查提供；对齐≠16 KiB 设备上实跑。
