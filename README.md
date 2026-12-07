<div align="center">

# PocketOrca-LLM

**A local LLM server built for Qualcomm chips**

Hexagon NPU · Adreno GPU · CPU — three engines + MTP speculative decoding · MoE expert streaming up to 35B on a 12 GB phone · OpenAI-compatible endpoint · Built-in SearXNG-compatible search service · Built-in RAG knowledge base with chat memory · Speech services · MCP server (29 tools) · Notification summarization & proactive push · Local inference, nothing uploaded

Free forever · No ads · No in-app purchases

[Download latest](../../releases/latest) · [User Guide](docs/USER-GUIDE.md) · [Release notes](docs/RELEASE-NOTES-v1.5.3.en.md) · [Report an issue](../../issues)

[中文](README.zh-CN.md)

</div>

---

> [!IMPORTANT]
> Plug your phone in while running and keep it cool.<br>
> This app ships **no model files** — download a GGUF model yourself after installing (see [User Guide §2](docs/USER-GUIDE.md#2-download-models)).<br>
> Built on [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT). Many thanks to the open-source community.

## Optional LiteRT-LM build

Choose a local `.litertlm` model in the service's model picker, select LiteRT GPU or LiteRT CPU and start the service. The text backend supports streaming chat, system and conversation history, the configured port and bearer key. Turn off chat tool mode when using LiteRT. Selecting a GGUF restores the previous GGUF engine.

Build with JDK 21, Android SDK 36, and Gradle 8.11.1 using `gradle :app:assembleLitertDebug`. The ARM64 test APK targets Android 13 and later and installs alongside the official app as `com.dawoer.npullm.litert`. The Gradle build verifies and extracts the existing native libraries from the upstream v1.5.3 release.


## What is it

PocketOrca-LLM turns your Snapdragon phone into an LLM server for your local network:

- **Three engines, on demand**: Hexagon NPU / Adreno GPU (OpenCL) / CPU — pick per device and model quantization
- **MoE expert streaming (hidden profile)**: run 35B-class MoE models (e.g. Qwen3.6-35B-A3B) on a 12 GB phone — ~5-6 token/s on a Galaxy S25 via expert streaming from storage (O_DIRECT); appears automatically when the model browser detects an MoE model
- **Built-in search service (SearXNG-compatible)**: a local `/search?format=json` endpoint serving 6 engines (Bing / Baidu / Sogou / DuckDuckGo / Wikipedia / GitHub) — plug any agent straight into your phone for web search, no intermediate server; structured direct answers for stock & weather queries, per-engine circuit breakers, configurable port (default 8081)
- **Web-connected chat**: with both the inference server and the search service running, the Chat page can search the web while answering
- **Built-in RAG knowledge base service**: standalone service on port 8082 (`/v1/rag/{status,index,search,drop}` + OpenAI-compatible `/v1/embeddings`) with a bundled bge-small-zh-v1.5 embedding model (~26 MB) — index markdown / text / source code files (31 whitelisted extensions) into a local vector store and serve retrieval to any agent; automatic access key, multi-library search, millisecond-level incremental re-indexing
- **Chat memory & KB injection**: chat history is persisted locally and can be indexed into the knowledge base with time-decay recall (30-day half-life); the Chat page can inject relevant knowledge base passages into the prompt automatically (visible as "KB: N passages" on the bubble)
- **Reasoning separated from answers**: model thinking streams are shown as a separate "Thinking…" indicator and never leak into chat bubbles, saved history, or the memory store
- **Speech services (TTS + ASR, sherpa-onnx)**: two fully independent services — TTS on port 8084 (`POST /v1/audio/speech`, OpenAI-compatible shape, returns wav; melo-tts-zh_en fp32) and ASR on port 8085 (`POST /v1/audio/transcriptions`; SenseVoice-small, zh/yue/en/ja/ko) — each with its own process, foreground notification and access key; chat page adds push-to-talk and streaming auto-read (speech starts while the model is still generating, segmented and pre-synthesized for gapless playback); model packs imported as zip with structural validation (VITS family for TTS, SenseVoice family for ASR)
- **MCP server (29 tools) + notification summarization & proactive push**: a built-in MCP server (Streamable HTTP + bearer key, LAN-only by default) lets agents operate the phone remotely — UI actions, screenshots, clipboard, settings, apps, communications and notifications; notifications are archived locally → summarized on timer/volume triggers → proactively pushed to both the notification shade and the agent, all on-device with no data leaving the phone
- **Multimodal chat**: send images (vision models like Qwen3-VL / Qwen2.5-VL, mmproj auto-loaded) and voice notes (recognition models like Qwen3-ASR) on the NPU/GPU/MTP engines
- **Session persistence**: save / restore / delete sessions — restore rehydrates the KV cache directly (no prefill) and replays the history for seamless continuation
- **Anthropic-compatible endpoint**: `/v1/messages` — Claude Code connects straight to the phone (`ANTHROPIC_BASE_URL=http://<phone-ip>:8080`)
- **OpenAI-compatible endpoint**: `http://<phone-ip>:8080/v1/chat/completions` — OpenWebUI, ChatBox, SillyTavern, or any standard client connects directly
- **Stays online in the background**: survives screen-off, being swiped away, and unplugging; auto-revives within 1.5 s if the system kills the process 
- **Tuning playground**: temperature / top_k / top_p / min_p / repeat_penalty / system prompt, applied instantly
- **Two chat modes**: stream locally, or connect to any remote OpenAI-compatible API
- **Privacy**: model loading and inference run entirely on the phone — nothing is ever uploaded; the API key is stored encrypted (Android Keystore, AES-GCM)

## Quick start

1. Install the APK from [Releases](../../releases/latest), then grant the three permissions in order: **battery exemption / all-files access / notifications** (allow all — the battery exemption is what keeps the server alive with the screen off)
2. Download a GGUF model from [hf-mirror.com](https://hf-mirror.com) or [modelscope.cn](https://modelscope.cn) and drop it anywhere on the phone (rule of thumb: 4B-and-under models for 8 GB devices, up to 9B for 12 GB, experiment freely on 16 GB+; author-tested ceiling: Qwen3.5-9B-Q4_K_M (GPU/CPU), Qwen2.5-7B-Q4_0 (NPU); 35B-class MoE models run on 12 GB phones via the MoE expert-streaming profile)
3. On the **Server** tab: pick the model file → pick an engine → start
4. Point any OpenAI-compatible client on your network to `http://<phone-ip>:8080/v1`

Step-by-step details in the [User Guide](docs/USER-GUIDE.md).

## Screenshots

| Services page | RAG knowledge base | Chat with KB injection | Settings |
|---|---|---|---|
| ![](docs/screenshots/Fusion-servers.jpg) | ![](docs/screenshots/RAG-server.jpg) | ![](docs/screenshots/Chat-RAG.jpg) | ![](docs/screenshots/Settings.jpg) |

## Build from source

```bash
# 1. Bring your own build environment: JDK 21, Android SDK (aapt2/d8/apksigner), Android NDK r27
# 2. Grab the NPU/GPU inference runtime (ocl-libs, ~210 MB) from the Release attachments and extract it at the repo root
# 3. Edit the SDK/NDK paths and version numbers at the top of scripts/build.sh, then run:
bash scripts/build.sh          # output: app-release.apk
bash scripts/build-verify.sh   # integrity check (lib closure / manifest / assets)
```

Prebuilt Hexagon skels (`prebuilt/htp-libs-16k`) and the vendor closure (`prebuilt/vendor`) are included in the repo.

## Performance

- **Recommended**: Snapdragon 8 Gen 2 or newer, 12 GB+ RAM
- **NPU engine**: Snapdragon 8 Elite and later (HTP v75+). Use Q4_0 / IQ4_NL / Q4_K_M / Q3_K_M GGUF files for NPU — see the NPU table below
- **Measured speeds** (Galaxy S25, OneUI 8.0): ~30 t/s for 1B Q4_0; a steady 10 t/s for Qwen2.5-7B-Q4_0 (NPU)
- **Context**: ≤32K recommended on 12 GB devices
- MediaTek and other ARMv8 devices: the CPU engine is worth a try

## Compatibility (measured, as of 2026-09)

> Only the author's own devices have been tested. Other devices may hit incompatibilities from chip, OS, or driver differences — if yours misbehaves, please [open an issue](../../issues) (device + engine + quantization format).

### CPU engine — theoretically any Android phone released after 2023

Qualcomm / MediaTek / other ARMv8+ chips are all worth a try. Older chips (A53/A55 little cores) will run but slowly; small quants (Q4_0 / Q4_K_M) with 4 GB+ RAM recommended. Please test and report back.

### GPU engine — Adreno (OpenCL), Snapdragon 8 series

| SoC | Adreno | Status |
|---|---|---|
| Snapdragon 8 Elite Gen 5 | 840 | ✅ Verified |
| Snapdragon 8 Elite | 830 | ✅ Main test device |
| Snapdragon 8 Gen 5 | 830 | ⚠️ Untested |
| Snapdragon 8 Gen 3 | 750 | ✅ Verified |
| Snapdragon 8 Gen 2 | 740 | ✅ Q4_K garbled output fixed (via the llama.cpp upgrade); still slower than CPU, which remains recommended |

MediaTek (Mali) GPUs are not supported for the GPU engine — use CPU.

### NPU engine — Hexagon

| SoC | HTP arch | Status |
|---|---|---|
| Snapdragon 8 Elite (SM8750) | v75 | ✅ Verified (~23 t/s at 1B; ~10 t/s at 7B Q4_0; Qwen3-8B Q4_0/IQ4_NL verified working) |
| Snapdragon 8 Elite Gen 5 (SM8850) | v85 | ⚠️ Kernel ready (v1.5.1) — awaiting a test device |
| Snapdragon 8 Gen 5 | Newer Hexagon | ⚠️ Untested |
| Snapdragon 7+ Gen 3 (SM7675) | v73 | ⚠️ Awaiting a test device |
| Snapdragon 8 Gen 2 | v73 | ⚠️ Incomplete upstream support — small models (≤4B) work |

> Upstream llama.cpp support for Hexagon keeps expanding: the NPU path now runs Q4_0 / IQ4_NL as well as the K-quants Q4_K / Q6_K / Q3_K / Q2_K (v1.4.2, with Q3_K matching Q4_K_M in speed); MTP-family speculative decoding ships on the MTP engine profile. Largest verified model: Qwen3.5-9B (Q4_K_M, NPU/GPU/CPU).
> All measured speeds were taken on a Galaxy S25 (OneUI 8.0).

Older 7-series chips (Gen 1 / Gen 2, v69) have no NPU engine — use CPU / GPU.

> [!NOTE]
> Real-world compatibility and performance vary by device and OS version — measure for yourself. Issue reports with your results are very welcome; they help fill out this matrix.

## Known limitations

- ~~Qwen3-family models deadlock the NPU engine~~: fixed in v1.3.8 (upstream llama.cpp fix)
- ~~Snapdragon 8 Gen 2 GPU driver bug (garbled Q4_K output)~~: fixed in v1.3.8
- MediaTek devices: CPU engine only
- Sustained inference runs hot — plug in and watch the temperatures

## Tech stack

llama.cpp (MIT) · Hexagon SDK 6.7 · Android NDK r30 · hand-rolled build chain (aapt2 + d8 + apksigner) · WebView + JS bridge · 16 KB page-size compliant · targetSdk 36

## Official channels

- **GitHub Releases** (this repo) — primary distribution, English
- **Gitee (official Chinese mirror)**: https://gitee.com/PocketOrca/pocket-orca-llm — same releases, Chinese; convenience for users in mainland China
- Any other website or app store offering "PocketOrca-LLM" APKs is **not endorsed by us** — we cannot guarantee those binaries have not been tampered with. Verify the SHA-256 / MD5 of every download against the values published in each release's notes.

## License

MIT for this app's own code — see [LICENSE](LICENSE). llama.cpp and its dependencies keep their own licenses; the Qualcomm Hexagon components in the prebuilt directories are for building and running on your own Qualcomm hardware only.

## Contact

- Email: pocketorca.dev@gmail.com
- WeChat: PocketOrca
- For bugs and compatibility reports, please open an [Issue](../../issues) first.
