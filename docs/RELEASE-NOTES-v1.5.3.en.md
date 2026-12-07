# PocketOrca-LLM v1.5.3 Release Notes

This update gives the phone "hands" and "eyes": the phone itself becomes an MCP server that agents can operate remotely via the standard MCP protocol; notification summarization now runs a fully local loop with proactive push, letting a purely reactive AI start doing proactive work; and the inference engine moves to Hexagon 2.0 with measured speedups across every tier. All summarization, archiving and pushing happen on-device — no data leaves the phone.

## 1. Notification Summarization & Proactive Push (New)

Smart notification digesting, entirely on-device: the AI classifies which notifications matter and which can be ignored, saving you time. Pipeline: listen for notifications → archive locally → trigger summary by timer or volume → proactively push to both the local notification shade and the agent. Failures are never consumed and no data is lost; no cloud involved at any point.

| Capability | Details |
|---|---|
| Local archive | Deduplicated by `package\|key\|body hash`, grouped by conversation; auto-pruned when over capacity |
| Triggers | Timer + volume threshold; the status line shows the next alarm time |
| Proactive push | Summary goes to both local notifications and the agent; the agent side clears pending deliveries on receipt. Local = drafted by the on-device model, never leaves the phone; Agent = digest uploaded, agent composes the message |
| Throttling | At least 15 minutes between pushes, max 6 per hour; failures are not consumed and are retried next round |
| Query interface | 3 read-only MCP tools: `notif_stats` / `notif_query` / `notif_export` |
| Settings card | Pipeline (Local / Agent / Both / Off), interval (incl. off), volume threshold (incl. off), whitelist; a standalone summary card keeps only the latest entry, tap the notification to jump to it |

- **Trigger/listener decoupling**: the timer uses system alarms, so summaries fire on schedule even if the listener service isn't running.
- Manual trigger / agent trigger / config change / listener reconnection all reschedule the next alarm.
- WeChat / QQ are grouped per conversation, "@me" mentions are promoted to the highest tier, and verification codes remain masked.

## 2. MCP Server: 29 Tools

The phone can become a "device operated by agents": a built-in MCP server (Streamable HTTP + Bearer key, LAN access by default) whose tool surface covers UI operation, screenshots, clipboard, settings, apps, communications and notifications. The MCP module is standalone, uses Shizuku authorization, and in principle runs on any Android device regardless of CPU. Unauthorized tools never appear in the reported tools/list.

| Category | Tools |
|---|---|
| Device & diagnostics | `device_state`, `device_diagnose` |
| UI operations | `ui_dump`, `ui_tap`, `ui_tap_xy`, `ui_swipe`, `ui_swipe_xy`, `ui_type`, `ui_back` |
| Screen | `screen_capture` (single-frame screenshot — the fallback when `ui_dump` returns an empty tree on WebView / Flutter / custom-drawn UIs) |
| Clipboard | `clipboard_write` |
| Audio | `audio_set_volume`, `tts_speak` |
| Settings | `settings_get`, `settings_set`; plus 4 semantic settings tools: `set_brightness` (percent 0-100), `set_font_size` (enum), `set_screen_timeout` (minutes), `set_night_mode` — plain-language units for small models instead of raw key/value pairs |
| Apps | `apps_launch`, `foreground_now`, `notifications_list` |
| Notification archive | `notif_stats`, `notif_query`, `notif_export` (all read-only) |
| Communications | `sms_list`, `calllog_list`, `contacts_list` |
| Events | `events_poll` (works with quiet hours) |

Design notes:

- Privacy- and finance-related apps such as WeChat, Alipay and banking apps are entirely inaccessible.
- **Coordinates never leave the phone**: `ui_dump` returns only indexes, labels and types; tap by index with `ui_tap`. `ui_tap_xy` exists only for screenshot-fallback scenarios, and automatically compares pixels/node trees afterwards — if it judges "nothing was tapped", it circuit-breaks.
- The `ui_dump` response uses `window_note` to flag popup/dialog windows (window size ≠ screen size) and `screen_note` to flag "input sent but screen read failed". Both are **response fields, not tools**.
- Sending SMS (`messages_send`) is not offered; SMS remains read-only.
- Every tool was verified end-to-end on real devices, in multiple rounds.

Supporting infrastructure:

- **MCP sub-page tool test bench**: call any tool directly and inspect raw responses without standing up an agent.
- **Double-tap to reset the key** (keep your key safe and never leak it; the server is reachable on the LAN only by default. For safety, test MCP features with a spare phone and reset the key regularly. The developer is not liable for any incident).
- **Chat page 🛠 tool mode (off by default)**: the chat model can call MCP tools directly, with only the 6 tools "small models get right" (the 4 semantic settings tools — `set_brightness` (percent 0-100), `set_font_size` (enum), `set_screen_timeout` (minutes), `set_night_mode` — plus `device_state` and `sms_list`); up to 16 tool-loop rounds, with same-argument circuit breaking.

## 3. Inference Engine: Hexagon 2.0

All 16 llama.cpp engine binaries overhauled: Hexagon 2.0 kernel, int8-HMX W8A8, asynchronous DMA, tensor repack. Figures below are 2026-12-04 re-benchmarks on a Galaxy S25 (v1.5.2 release build vs this build; same streaming timing method, temperature=0, multiple runs until stable):

| Tier | Prefill (first token) | Generation (t/s) |
|---|---|---|
| Qwen3.5-2B-Q4_K_M (NPU) | Parity (small weights — neither generation is prefill-bound) | **27.8 → 43.5 (+57%)** |
| Qwen3.5-4B-Q4_0 (NPU) | **1.7×** | 15.1 → 20.0 (+33%) |
| Qwen3.5-4B-MTP-Q4_K_M | **3.5×** | 17.2 → 18.2 (+6%) |
| Qwen3.5-9B-Q3_K_M (NPU) | **1.7×** | 10.3 → 13.0 (+26%) |
| Qwen3.5-9B-MTP-Q4_K_M | **2.5×** | Short rounds 11.7–11.9; collapses under sustained load (see known issues) |

- One-line summary: **first token on long prompts ~70% faster, generation ~30% faster; the 2B tier generates 57% faster.**
- Long-context first-token latency goes from seconds to sub-second (782-token prompt, 4B-MTP: ~1.7s → 0.5s).
- The 4B / 9B tiers were cross-verified consistently — treat as settled.
- CPU tier unchanged.
- Accuracy: same-parameter outputs are near-identical between the old and new baselines — no regression.

## 4. Snapdragon 8 Gen 2 (SM8550) NPU Fix (New)

This release fixes NPU-tier support on 8 Gen 2 devices (Hexagon v73), clearing all three blockers on that path; verified working again on a Galaxy S23U:

- After the fix, S23U (8 Gen 2) runs 2B Q4_K_M fully on the NPU: prefill ~48 t/s, generation ~29 t/s.
- **Limitation**: 8 Gen 2's mappable CDSP memory is ~3.3GB, while 4B at full offload needs 4.1GB and hits the wall. 4B only limps along with reduced `-ngl` / reduced ctx (~9.7 t/s at ctx≤2048) — not recommended. **On 8 Gen 2, use the 2B tier; treat 4B as experimental.**

## 5. Chat Page Persistence

- Chat history is stored in a local database and survives restarts and reinstalls.
- Cold start backfills the most recent 50 messages; scroll to the top to page through older history.
- 📎 → "New conversation" inserts a segment marker and opens a new context without clearing the screen; context is taken from the current segment only.
- Model replies are persisted before being spoken aloud.
- If the inference service isn't running when you start a new conversation, it is first started with the service-page parameters; if startup fails, times out, or no model is selected, no new segment is created and no marker inserted.

## 6. UI & Localization

- Settings-page "User guide" now links to the official website; the About card adds a GitHub star button.

## 7. Fixes

- **Chat history loss**: model replies weren't persisted and a reinstall left a blank screen on cold start — see section 5.

## 8. Known Issues

1. **9B-MTP (5.9GB) can't sustain load on 16GB-class devices**: the first few rounds run at 11.7–11.9 t/s, then it falls off a cliff (measured 10.1→7.3→5.2→3.6) and eventually crashes. Use **9B Q3_K_M** (4.7GB, stable in both releases) on such devices; treat 9B-MTP as experimental.
2. **4B at full offload doesn't work on 8 Gen 2**: limited by mappable CDSP memory (~3.3GB) — use 2B.
3. **"New conversation" segmentation in chat history**: switching languages or reloading the page silently starts a new segment; model replies that were swallowed earlier cannot be recovered.
4. **Notification summarization and the main model both resident uses considerable memory** — on low-memory devices, start them on demand.

## Install

Download `PocketOrca-LLM-v1.5.3-release.apk`

- Requirements: Android 12+, arm64; signed with the same certificate as v1.5.0 / v1.5.1 / v1.5.2 and can be installed directly over them.
- File size 129,099,688 bytes; MD5 `1fbe7e77382f4af51bff256b61cd20f8` (vc220 build)
- After installing, confirm the version shows 1.5.3 on the settings page; if any inference service is running before the upgrade, stop each service first; after upgrading, stop → start each service you use once on the services page.

Website: www.pocketorca.com
GitHub repository: https://github.com/PocketOrca/PocketOrca-LLM/releases

> 中文版（Chinese version）：[docs/RELEASE-NOTES-v1.5.3.md](docs/RELEASE-NOTES-v1.5.3.md)
