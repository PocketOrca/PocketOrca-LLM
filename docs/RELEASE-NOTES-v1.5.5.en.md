# PocketOrca-LLM v1.5.5 Release Notes

This is a hotfix release for NPU compatibility.

## Fixes

- **NPU startup failures on some OnePlus devices** (FastRPC err 114 / HTP session 0x72) are fixed. Verified on device: Qwen3.5-4B and Gemma 4 E4B inference and vision all work.
- **GPU engine** (Adreno 830): garbled output is fixed, and inference speed improved after the fix.
- Root cause: the DSP library closure mixed vendor/system binder-family libraries, breaking the HAL lookup. System ABI-stable libraries are now always taken from `/system/lib64` first.

## Install

Download `PocketOrca-LLM-v1.5.5-release.apk`

- Requires Android 12+, arm64. Signed with the same certificate as v1.5.x — installs over the top.
- Size 129,103,784 bytes; MD5 `850da45d7082b790cc6dec19697d2472`
- After installing, confirm version 1.5.5 in Settings. If any service was running before the upgrade, stop and start each service once on the Server page.

Website: www.pocketorca.com
GitHub: https://github.com/PocketOrca/PocketOrca-LLM/releases
