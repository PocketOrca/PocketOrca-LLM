# PocketOrca-LLM v1.5.5 更新日志

本版为 NPU 兼容性修复版。

## 修复

- **部分一加机型 NPU 档启动失败（FastRPC err 114 / HTP session 0x72）已修复，实测 Qwen3.5-4B 与 Gemma 4 E4B 推理及视觉识别正常。
- **GPU 档**（Adreno 830）：输出乱码已修复，修复后推理速度亦有提升。
- 根因均为 DSP 库闭包混用 vendor/system 的 binder 系列库打坏 HAL 查找，现系统公共库一律优先取 /system/lib64。

## 安装

下载 `PocketOrca-LLM-v1.5.5-release.apk`

- Android 12 及以上，arm64，与 v1.5.x 同证书签名，可覆盖安装
- 文件大小 129,103,784 字节；MD5 `850da45d7082b790cc6dec19697d2472`
- 装完到设置页确认版本号 1.5.5；升级前先停掉各服务，升级后到服务页各「停 → 起」一次

官方网站：www.pocketorca.com
GitHub 仓库：https://github.com/PocketOrca/PocketOrca-LLM/releases
