# PocketOrca-LLM v1.5.6 Release Notes

This release adds an inference engine backend, LiteRT; reworks the MOE engine and the TTS speech pipeline, and fixes the GPU multimodal crash and streaming audio drops.

## New

- **Third inference engine backend: LiteRT (.litertlm models)**. The engine backend is now a three-way choice: llama.cpp / MOE / LiteRT, with exclusive switching (old engine stops before the new one loads). LiteRT runs as an in-process engine behind an OpenAI-compatible :8080 server (with SSE streaming) — fully transparent to consumers such as MCP and the tool loop.
- **LiteRT GPU engine** (OpenCL): measured Qwen3.5-4B int4 decode at 16.9 t/s, about 3.5× the CPU engine, with correct Chinese output.
- **TTS pipeline rework**: merged segments (longer opening segment, later segments joined to 60–120 characters) plus continuous PCM streaming via an in-process AudioTrack — synthesis and playback overlap, removing the per-segment WAV file switching gaps, with faster first audio.

## Improved

- **MOE engine now uses the latest upstream**: large MoE models such as Qwen4-35B-A3B now run directly on device; better KV prefix reuse across turns; SSE streaming, cancellation and concurrency protection aligned with upstream behavior.
- **Context size options extended**: 128K / 256K added (previously capped at 64K).

## Fixes

- **GPU (OpenCL) multimodal crash fix**: VL (vision-language) models crashed on service start in the GPU engine. Image Q&A with VL models works again; plain-text behavior unchanged.
- **TTS streaming drops/skips**: long replies were cut to the first few words of each segment before jumping to the next. Fixed per the upstream header semantics; verified on device that long replies play in full.
- Fixed a zombie drain on the TTS playback thread.
- Hardened streaming append against silent segment loss (longer timeout, failure logging, health-check caching).

## Install

Download `PocketOrca-LLM-v1.5.6-release.apk`

- Requires Android 12+, arm64. Signed with the same certificate as v1.5.x — installs over the top.
- Size 153,550,928 bytes; MD5 `556d20e96efa7a30395cd60f8616ecf4`
- After installing, confirm version 1.5.6 in Settings. If any service was running before the upgrade, stop and start each service once on the Server page.

Website: www.pocketorca.com
