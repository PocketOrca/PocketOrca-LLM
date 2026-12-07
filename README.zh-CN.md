<div align="center">

# PocketOrca-LLM

**专为高通芯片设计的本地大模型服务器**

Hexagon NPU · Adreno GPU · CPU 三引擎 + MTP 投机解码 + MoE 专家流式（12GB 手机跑 35B）· OpenAI 兼容端点 · 内置类 SearXNG 搜索服务 · 语音服务 · MCP 服务器（29 工具）· 通知汇总与主动推送 · 本地推理，数据不上传

永久免费 · 无广告 · 无内购

[下载最新版](../../releases/latest) · [使用手册](docs/USER-GUIDE-zh.md) · [发布说明](docs/RELEASE-NOTES-v1.5.3.md) · [报告问题](../../issues)

[English](README.md)

</div>

---

> [!IMPORTANT]
> 本软件在运行时建议插入充电器使用，并做好设备散热。<br>
> 本软件**不包含任何模型文件**，安装后需自行下载 GGUF 格式模型（[使用手册 §2](docs/USER-GUIDE-zh.md#2-下载模型)）。<br>
> 本软件基于 [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT) 构建，感谢开源社区。

## LiteRT-LM 可选版本

在「服务 → 模型」中选择本机的 `.litertlm` 文件，再选择 **LiteRT GPU** 或 **LiteRT CPU**，点击「启动服务」。切回 GGUF 时会恢复上次使用的 GGUF 引擎。上下文长度、端口和访问密钥沿用服务设置，CPU 模式还可调整线程数。此版本支持文本对话、流式输出以及本地 OpenAI 兼容接口。使用 LiteRT 时，请关闭 Chat 的工具模式。

开发环境使用 JDK 21、Android SDK 36 和 Gradle 8.11.1。运行 `gradle :app:assembleLitertDebug` 生成 ARM64 测试包（Android 13 及以上）。该构建从 v1.5.3 正式版提取原有原生库，并校验下载文件的 SHA-256。测试包使用独立包名 `com.dawoer.npullm.litert`，可与正式版并存。

## 它是什么

PocketOrca-LLM 把你的骁龙手机变成一台局域网 LLM 服务器：

- **三引擎按需选择**：NPU（Hexagon）/ Adreno GPU（OpenCL）/ CPU，按机型与模型量化自由选择
- **MoE 专家流式（隐藏档位）**：12GB 手机可跑 35B 级 MoE 模型（如 Qwen3.6-35B-A3B）——专家流式直读存储（O_DIRECT），三星 S25 实测约 5-6 token/s；浏览模型检测到 MoE 模型时自动出现该档位
- **内置搜索服务（类 SearXNG）**：本机提供 `/search?format=json` 标准接口，聚合 6 个引擎（Bing / 百度 / 搜狗 / DuckDuckGo / Wikipedia / GitHub）——第三方 Agent 直连手机即得联网搜索能力，无需中间服务；支持股价/天气结构化直答、单引擎熔断、端口可配置（默认 8081）
- **Chat 联网搜索**：本地推理服务与搜索服务均已启动时，Chat 页可边搜边答
- **语音服务（TTS + ASR，sherpa-onnx）**：两个完全独立的进程——TTS 端口 8084（`POST /v1/audio/speech`，OpenAI 兼容形态，返回 wav；melo-tts-zh_en fp32）、ASR 端口 8085（`POST /v1/audio/transcriptions`；SenseVoice-small，中/粤/英/日/韩），各自独立前台通知与访问 Key；Chat 页新增按住说话与流式自动播报（模型边吐字边出声，分段预合成接缝无空档）；模型包 zip 导入，按文件结构契约校验（TTS=VITS 族、ASR=SenseVoice 族）
- **MCP 服务器（29 个工具）+ 通知汇总与主动推送**：内置 MCP 服务器（Streamable HTTP + Bearer Key，默认仅局域网），Agent 可远程操作手机——UI 操作、截屏、剪贴板、设置、应用、通讯与通知；通知本地归档 → 定时/定量触发汇总 → 主动推送到本地通知与 Agent，全部在本机完成，数据不出手机
- **多模态聊天**：发图（视觉模型如 Qwen3-VL / Qwen2.5-VL，mmproj 自动加载）与语音便签（识别模型如 Qwen3-ASR），NPU/GPU/MTP 引擎下支持
- **会话落盘**：保存/恢复/删除会话——恢复直接还原 KV 缓存免 prefill，回放聊天记录无缝续写
- **Anthropic 兼容端点**：`/v1/messages`，Claude Code 可直连手机（`ANTHROPIC_BASE_URL=http://<手机IP>:8080`）
- **OpenAI 兼容端点**：`http://<手机IP>:8080/v1/chat/completions`，OpenWebUI、ChatBox、SillyTavern 等任何标准客户端直连
- **后台稳定在线**：息屏、滑卡、拔电不断连；进程被系统回收后 1.5 秒内自动复活
- **调参实验台**：temperature / top_k / top_p / min_p / repeat_penalty / system prompt 即时生效
- **Chat 双模式**：本地流式对话；也可直连任意远程 OpenAI 兼容 API
- **隐私**：模型加载与推理全部在本机完成，无任何数据上传；API Key 经 Android Keystore AES-GCM 加密存储

## 快速开始

1. 从 [Releases](../../releases/latest) 下载 APK 安装，打开后依次授予**电池豁免 / 所有文件访问 / 通知**三个权限（建议全允许，电池豁免保证息屏不断连）
2. 从 [hf-mirror.com](https://hf-mirror.com) 或 [modelscope.cn](https://modelscope.cn) 下载 GGUF 模型放到手机任意目录（RAM 与模型上限：8GB 以下建议 4B 及以下，12GB 建议不超 9B，16GB 可自行测试；作者实测上限：Qwen3.5-9B-Q4_K_M（GPU/CPU）、Qwen2.5-7B-Q4_0（NPU）；35B 级 MoE 模型经 MoE 专家流式档可在 12GB 手机上运行）
3. 回到「服务」页浏览选择模型 → 选引擎 → 启动
4. 局域网内任何 OpenAI 兼容客户端指向 `http://<手机IP>:8080/v1`

详细步骤见[使用手册](docs/USER-GUIDE-zh.md)。

## 应用截图

| 服务页 | 知识库 | Chat 知识库注入 | 设置 |
|---|---|---|---|
| ![](docs/screenshots/Fusion-servers.jpg) | ![](docs/screenshots/RAG-server.jpg) | ![](docs/screenshots/Chat-RAG.jpg) | ![](docs/screenshots/Settings.jpg) |

## 从源码构建

```bash
# 1. 自备构建环境：JDK 21、Android SDK (aapt2/d8/apksigner)、Android NDK r27
# 2. NPU/GPU 推理运行时（ocl-libs，约 210MB）从 Releases 附件下载，解压到仓库根目录
# 3. 修改 scripts/build.sh 顶部的 SDK/NDK 路径与版本号后执行：
bash scripts/build.sh          # 产物 app-release.apk
bash scripts/build-verify.sh   # 完整性验收（libs 闭包 / manifest / assets）
```

预编译的 Hexagon skel（`prebuilt/htp-libs-16k`）与 vendor 闭包（`prebuilt/vendor`）已随仓库分发。

## 性能要求

- **推荐**：骁龙 8 Gen 2 及以上，12GB+ RAM
- **NPU 引擎**：骁龙 8 Elite 及之后（HTP v75+）。跑 NPU 请选 Q4_0 / IQ4_NL / Q4_K_M / Q3_K_M 等已支持量化的 GGUF（详见下方 NPU 兼容表说明）
- **实测速度**（三星 S25，OneUI 8.0）：1B Q4_0 约 30 t/s；Qwen2.5-7B-Q4_0（NPU）稳定 10 t/s
- **上下文**：12GB RAM 建议 ≤32K
- 联发科及其他 ARMv8 机型可测试使用 CPU 引擎

## 兼容性说明（2026-09 实测定版）

> 作者仅在自有设备上实测，其他机型可能因芯片、系统版本、驱动差异存在不兼容；如遇问题请到 [Issues](../../issues) 反馈（附机型 + 引擎 + 模型量化格式）。

### CPU 引擎 — 理论上支持所有 2023 年之后上市的 Android 手机

高通 / 联发科 / 其他 ARMv8+ 均可尝试。老机型（A53/A55 小核）可跑但速度有限，建议小尺寸量化（Q4_0 / Q4_K_M）+ 4GB 以上 RAM，具体表现请自行测试并反馈。

### GPU 引擎 — Adreno (OpenCL)，高通 8 系

| SoC | Adreno | 状态 |
|---|---|---|
| 骁龙 8 Elite Gen 5 | 840 | ✅ 已验证 |
| 骁龙 8 Elite | 830 | ✅ 主力实测 |
| 骁龙 8 Gen 5 | 830 | ⚠️ 待验证 |
| 骁龙 8 Gen 3 | 750 | ✅ 已验证 |
| 骁龙 8 Gen 2 | 740 | ✅ Q4_K 系乱码已修复（随 llama.cpp 升级）；效率仍低于 CPU，推荐 CPU |

联发科（Mali GPU）暂不支持 GPU 引擎，请使用 CPU 引擎。

### NPU 引擎 — Hexagon

| SoC | HTP 架构 | 状态 |
|---|---|---|
| 骁龙 8 Elite (SM8750) | v75 | ✅ 已验证（1B 约 23 t/s；7B Q4_0 约 10 t/s；Qwen3-8B Q4_0/IQ4_NL 实测正常） |
| 骁龙 8 Elite Gen 5 (SM8850) | v79 | ⚠️ 待验证 |
| 骁龙 8 Gen 5 | 新代 Hexagon | ⚠️ 待验证 |
| 骁龙 7+ Gen 3 (SM7675) | v73 | ⚠️ 待真机验证 |
| 骁龙 8 Gen 2 | v73 | ⚠️ 上游支持不完整，小模型（≤4B）可用 |

> 上游 llama.cpp 对 Hexagon 的支持持续扩展：NPU 现已覆盖 Q4_0 / IQ4_NL 及 K 系量化的 Q4_K / Q6_K / Q3_K / Q2_K（v1.4.2，Q3_K 与 Q4_K_M 同速）；MTP 系投机解码随 MTP 引擎档发布。作者最大验证模型为 Qwen3.5-9B（Q4_K_M，NPU/GPU/CPU）。

更早的 7 系（Gen 1 / Gen 2, v69）不支持 NPU 引擎，请使用 CPU / GPU 引擎。

> [!NOTE]
> 实际兼容性与性能因机型和系统版本而异，请以实测为准。欢迎提交 issue 反馈你的机型实测结果，共同完善兼容矩阵。

## 已知限制

- ~~Qwen3 系模型在 NPU 引擎存在上游僵死问题~~：v1.3.8 已修复（上游 llama.cpp 修复随升级带入）
- ~~骁龙 8 Gen 2 GPU 驱动缺陷（Q4_K 系量化输出乱码）~~：v1.3.8 已修复
- 联发科机型仅支持 CPU 引擎
- 推理长时间高负载，注意散热

## 技术栈

llama.cpp (MIT) · Hexagon SDK 6.7 · Android NDK r30 · 手工构建链（aapt2 + d8 + apksigner）· WebView + JS 桥 · 16KB page-size 合规 · targetSdk 36

## 官方渠道

- **GitHub Releases**（本仓库）——主发布渠道，英文
- **Gitee 官方中文镜像**：https://gitee.com/PocketOrca/pocket-orca-llm —— 同步发布，中文界面
- 其它任何网站或应用商店提供的「PocketOrca-LLM」APK **均非官方**，我们无法保证其未被篡改。请以各版本发布页公布的 SHA-256 / MD5 校验值核对每一个下载文件。

## 许可证

MIT（本软件自身代码），详见 [LICENSE](LICENSE)。llama.cpp 及其依赖遵循各自的开源协议；预编译目录中的 Qualcomm Hexagon 组件仅限在用户自有高通设备上构建运行使用。

## 联系方式

- 邮箱：pocketorca.dev@gmail.com
- 微信：PocketOrca
- Bug 与兼容性反馈请优先走 [Issues](../../issues)
