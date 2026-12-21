#!/bin/bash
# NPU LLM APK v0.2.0 (spec v0.1.1) — jniLibs launch: the APK ships llama-server
# + full Hexagon runtime in lib/arm64-v8a/ (renamed libllamaserver.so).
# Manual aapt2+d8 chain (no Gradle), toolchain reused from ~/llama-apk.
set -euo pipefail
ROOT=/home/dawoer/npu-llm-apk
APP=$ROOT/app/src/main
BT=$HOME/llama-apk/sdk/bt34/android-14
AJ=$HOME/llama-apk/sdk/android-36/android.jar
JDK=$HOME/llama-apk/sdk/jdk-25.0.5.1+2/bin
# vc262: javac 21 只读 class v65，而 litertlm classes.jar 是 v69（Java 25 字节码）
# → 编译侧整体升 JDK25（--release 11 语义不变，仅读取上限放宽）；R8 9.6.3 与
# JDK25 兼容（Google maven 工具链自身带 bundle）。
# vc122: vendored pure-Java libs (search package: jsoup HTML extract, nanohttpd :8081)
LIB=$ROOT/libs-vendored
# vc104: d8 is a shell wrapper that execs `java` — on the VM java is not on
# PATH (G14 had it). Prepend once here; harmless when already present.
export PATH="$JDK:$PATH"
OUT=$ROOT/build
# Release signing: credentials live outside the repo in ~/.annpu-sign.env (chmod 600)
source $HOME/.annpu-sign.env
KEYS=$ANNPU_KS
KS_PASS=$ANNPU_KS_PASS
KEY_ALIAS=$ANNPU_KEY_ALIAS
# vc89: MTP 运行时 staging（master tip 526c43b8f + NDK r30 16KB 对齐 + draft-mtp）
# staging = build-mtp16 精确清单拾取（llama-server 闭包 9 库 + 4 htp skel + OCLstub），
# 替换 v1.1 树（58367713a，无 MTP 能力）。bmoe 闭包自成套不受影响。
SRC=$HOME/npu-llm-apk/mtp16-stage

# ---- version: SINGLE SOURCE OF TRUTH (v1.2.1) ----
# aapt2 manifest + index.html verLine + app.js APP_VER all injected from here.
# Bump ONLY these two lines each build; build-verify cross-checks the APK.
# vc77: VARIANT=std 三引擎正式版(包名不变) | VARIANT=beta PocketOrca-LLM-Moe (Beta)
#   beta = 独立包名 com.dawoer.npullm.moe + 桌面名 PocketOrca-LLM-Moe (Beta) +
#   versionCode=VC+1 + verLine 与 std 同款（vc111：去 -Moe 后缀与 BigMoeOnEdge 署名）；
#   JS 侧 _bmoeOn 由用户开关「启用MOE服务」控制（vc137 起不再构建期注入；
#   localStorage npullmMoeSvc，默认关；关闭时不检测 GGUF 是否 MoE）。
#   版本号 UI 全变体只显示 1.4.0，build 号仅留在 versionCode/日志（用户要求）。
VC=275
VN=1.5.6
VARIANT=${VARIANT:-std}
# vc105: bmoe 闭包全变体打包（服务页 MoE 检测 + O_Direct 导入启动走 bmoe
# --session 引擎；vc137 起由用户开关「启用MOE服务」控制，默认关）。
BMOE_FLAG=true
APP_ID=com.dawoer.npullm
APP_LABEL="PocketOrca-LLM"
UI_TAG="$VN · llama.cpp (MIT)"
if [ "$VARIANT" = beta ]; then
  BMOE_FLAG=true
  APP_ID=com.dawoer.npullm.moe
  APP_LABEL="PocketOrca-LLM-Moe (Beta)"
  VC=$((VC+1))
  UI_TAG="$VN · llama.cpp (MIT)"
fi
V="$VN (build $VC)"

echo "== version: $V (variant=$VARIANT, appId=$APP_ID, label=$APP_LABEL) =="
# inject into index.html verLine placeholder
sed -i "s|<div id=\"verLine\">[^<]*</div>|<div id=\"verLine\">$UI_TAG</div>|" $APP/assets/index.html
grep -q "id=\"verLine\">$UI_TAG" $APP/assets/index.html || { echo VERLINE_INJECT_FAILED; exit 1; }

rm -rf $OUT/classes $OUT/dex $OUT/base.apk $OUT/aligned.apk $OUT/lib
mkdir -p $OUT/classes $OUT/dex

echo "== terser (minify+obfuscate app.js) =="
# vc77: pristine 快照机制。app.js 会被 terser 原地覆盖（且本工程无 git），
# 首次构建前把源文件备份到 app/assets/app.js.pristine；后续构建一律从快照恢复，
# 保证 std/beta 双变体都能从同一纯净源出发（bmoe 开关/徽章等构建期注入可重入）。
if [ ! -f $APP/assets/app.js.pristine ]; then
  cp $APP/assets/app.js $APP/assets/app.js.pristine
fi
cp $APP/assets/app.js.pristine $APP/assets/app.js
# vc151: the bmoe engine refuses a turn when prompt + n_predict exceeds n_ctx, and the bridge
# reports that refusal as an SSE error event under HTTP 200. The streamer must surface it, or the
# chat bubble shows "(空回复)" for a turn that never generated a token.
grep -q "optJSONObject(\"error\")" app/src/main/java/com/dawoer/npullm/ServerChatStreamer.java || { echo VC151_SSE_ERROR_SWALLOWED; exit 1; }
grep -q "errMsg != null && tok == 0" app/src/main/java/com/dawoer/npullm/ServerChatStreamer.java || { echo VC151_SSE_ERROR_DROPPED; exit 1; }

# vc161: HTP v85 support. (1) v85 skel (SDK 6.7 / Tools 21.0.04) must be staged;
# (2) host degrades to the highest shipped skel when the device arch has no skel
# (v83, or anything newer than the shipped set) instead of failing at session open;
# (3) the v85 skel target only builds when the installed SDK knows v85, so SDK 6.6
# builds stay green.
[ -f $SRC/libggml-htp-v85.so ] || { echo VC161_SKEL_V85_MISSING; exit 1; }
[ $(stat -c %s $SRC/libggml-htp-v85.so) -gt 900000 ] || { echo VC161_SKEL_V85_TOO_SMALL; exit 1; }
grep -q "static int ggml_hexagon_pick_shipped_arch(int arch)" $HOME/llama.cpp/ggml/src/ggml-hexagon/ggml-hexagon.cpp || { echo VC161_HOST_FALLBACK_MISSING; exit 1; }
grep -q "opt_arch = ggml_hexagon_pick_shipped_arch(opt_arch);" $HOME/llama.cpp/ggml/src/ggml-hexagon/ggml-hexagon.cpp || { echo VC161_HOST_FALLBACK_UNCALLED; exit 1; }
grep -q "hexagon: installed SDK has no v85 branch, skipping v85 skel" $HOME/llama.cpp/ggml/src/ggml-hexagon/CMakeLists.txt || { echo VC161_V85_SDK_GATE_MISSING; exit 1; }
grep -q "libggml-htp-v85.so" $ROOT/build-verify.sh || { echo VC161_VERIFY_V85_MISSING; exit 1; }

python3 $ROOT/patch-app.py $APP/assets/app.js.pristine $APP/assets/app.js
# vc105: MoE 服务页表单变换（GgufProbe 桥 + MOE 引擎 + O_Direct 导入门禁）
python3 $ROOT/patch-vc105.py $APP/assets/app.js
# vc108: MoE 细节调整 — 引擎表单（BigMoE 按钮删除/参数统一表单）+ Chat bmoe 死路修复
python3 $ROOT/patch-vc108.py $APP/assets/app.js
# vc118 batch2: 设置页 系统提示词 + 自定义 CLI 参数框（doStart 13参 + npullmCliArgs）
python3 $ROOT/patch-vc118.py $APP/assets/app.js
python3 $ROOT/patch-vc119.py $APP/assets/app.js
python3 $ROOT/patch-vc120.py $APP/assets/app.js
# vc122: WebSearch — Chat 🔍 注入 + 设置页卡 + :8081 状态卡 + 日志页改搜索页
python3 $ROOT/patch-vc122.py $APP/assets/app.js
# vc123: Engine card UI — zh-TW/en i18n + toggle renderer + req counter
python3 $ROOT/patch-vc123.py $APP/assets/app.js
# vc124: 2nd-batch engines UI — speed test button + region select (app.js only;
# HTML side is injected by patch-vc124-html.py below)
python3 $ROOT/patch-vc124.py $APP/assets/app.js
python3 $ROOT/patch-vc131.py $APP/assets/app.js
# vc132 batch3: endpoint /v1+publicOn form + wsAddr row + btnWs redesign
python3 $ROOT/patch-vc132.py $APP/assets/app.js
# vc133 batch4: search port configurable (SearchConfig.searchPort + wsPortGet/Set bridge
# + :8081->:N dynamic labels + port row on the search page; HTML side is injected
# by apply-vc133-html.py which already ran once)
python3 $ROOT/patch-vc133.py js
grep -q "wsPortSave" $APP/assets/app.js || { echo VC133_JS_PORTSAVE_MISSING; exit 1; }
grep -q "renderWsPort" $APP/assets/app.js || { echo VC133_JS_PORTRENDER_MISSING; exit 1; }
grep -q '"搜索服务":"搜尋服務"' $APP/assets/app.js || { echo VC133_I18N_TW_MISSING; exit 1; }
grep -q '"搜索服务":"Search service"' $APP/assets/app.js || { echo VC133_I18N_EN_MISSING; exit 1; }
grep -q '"局域网设备通过下面的地址访问搜索":"LAN devices reach search via the address below"' $APP/assets/app.js || { echo VC133_I18N_HINT_EN_MISSING; exit 1; }
grep -q '"服务端点":"Endpoint"' $APP/assets/app.js || { echo VC133_I18N_EP_EN_MISSING; exit 1; }
! grep -q '"今日请求数"' $APP/assets/app.js || { echo VC133_REQTODAY_KEY_REMAINS; exit 1; }
# vc136: search-page restyle (HTML side = apply-vc136-html.py, one-shot) + chat ws
# button state fix + engine drawer; verLine tag is derived from VN now.
python3 $ROOT/patch-vc136.py
grep -q "btnWsMain" $APP/assets/app.js || { echo VC136_CTA_MISSING; exit 1; }
grep -q 'classList.toggle("searching"' $APP/assets/app.js || { echo VC136_SEARCHING_MISSING; exit 1; }
grep -q "npullmEnginesOpen" $APP/assets/app.js || { echo VC136_DRAWER_KEY_MISSING; exit 1; }
grep -q '"启动搜索服务":"Start search service"' $APP/assets/app.js || { echo VC136_I18N_EN_MISSING; exit 1; }
grep -q '"启动搜索服务":"啟動搜尋服務"' $APP/assets/app.js || { echo VC136_I18N_TW_MISSING; exit 1; }
grep -q 'id="btnWsMain"' $APP/assets/index.html || { echo VC136_HTML_CTA_MISSING; exit 1; }
grep -q 'id="wsCompatCard" style="display:none"' $APP/assets/index.html || { echo VC136_HTML_COMPAT_MISSING; exit 1; }
! grep -q 'id="wsSrvToggle2"' $APP/assets/index.html || { echo VC136_HTML_DUP_TOGGLE_REMAINS; exit 1; }
grep -q 'id="setEndpointCard" style="display:none"' $APP/assets/index.html || { echo VC136_HTML_SETTINGS_DUP_MISSING; exit 1; }
# vc137: settings-page "启用MOE服务" switch (default OFF).  Off => the service page
# "浏览选择 GGUF" never probes the GGUF header for a MoE architecture; the MoE engine
# form stays hidden.  On => probe + form.  State lives in localStorage npullmMoeSvc.
python3 $ROOT/patch-vc137.py
# vc254: the old switch was replaced by the engine backend selector
# (#engineBkSeg: llama.cpp / MOE / LiteRT placeholder, default llama.cpp).
grep -q 'id="engineBkSeg"' $APP/assets/index.html || { echo VC254_HTML_SEG_MISSING; exit 1; }
grep -q '"启用MOE服务":"Enable MoE service"' $APP/assets/app.js || { echo VC137_I18N_EN_MISSING; exit 1; }
grep -q '"启用MOE服务":"啟用MOE服務"' $APP/assets/app.js || { echo VC137_I18N_TW_MISSING; exit 1; }
grep -q "npullmMoeSvc" $APP/assets/app.js || { echo VC137_JS_KEY_MISSING; exit 1; }
grep -q "function moeSvcSet(" $APP/assets/app.js || { echo VC137_JS_SETTER_MISSING; exit 1; }
grep -q "function moeProbe(){if(!_bmoeOn){" $APP/assets/app.js || { echo VC137_JS_PROBE_GATE_MISSING; exit 1; }
! grep -q "var _bmoeOn=true;" $APP/assets/app.js || { echo VC137_JS_DEFAULT_ON_REMAINS; exit 1; }
# vc254: engine backend selector (llama.cpp / MOE / LiteRT placeholder) replaces
# the vc137 switch.  _bmoeOn is derived from the backend choice; legacy
# npullmMoeSvc is migrated read-only.  LiteRT only toasts and never switches.
python3 $ROOT/patch-vc254-js.py
grep -q 'npullmEngineBackend' $APP/assets/app.js || { echo VC254_BK_STORE_MISSING; exit 1; }
grep -q '"litert"===' $APP/assets/app.js || { echo VC254_LITERT_PLACEHOLDER_MISSING; exit 1; }
grep -q 'function engineBkRender' $APP/assets/app.js || { echo VC254_RENDER_MISSING; exit 1; }
grep -q 'id="engineBkSeg"' $APP/assets/index.html || { echo VC254_HTML_SEG_MISSING; exit 1; }
grep -q '"引擎后端":"Engine backend"' $APP/assets/app.js || { echo VC254_I18N_EN_MISSING; exit 1; }
grep -q '"引擎后端":"引擎後端"' $APP/assets/app.js || { echo VC254_I18N_TW_MISSING; exit 1; }
# vc255: MOE 档只显示 moe UI，不做 GGUF 头检测（用户 1216 测报）。
# llama.cpp 档行为零改动；bmoeList 名称匹配保留维持导入门禁。
python3 $ROOT/patch-vc255-js.py
grep -q 'window._moeIsMoe=!0,window._moeProbePath=null' $APP/assets/app.js || { echo VC255_PROBE_FORCED_MISSING; exit 1; }
grep -q 's.style.display="block",g&&(g.style.display="none")' $APP/assets/app.js || { echo VC255_RENDER_UNCOND_MISSING; exit 1; }
if grep -Fq 'bridge("moeProbe"' $APP/assets/app.js; then echo VC255_HEADER_SNIFF_REMAINS; exit 1; fi
grep -q 'id="engineBkSeg" style="width:100%;"' $APP/assets/index.html || { echo VC255_HTML_SEG_FULLWIDTH_MISSING; exit 1; }
grep -A1 'data-i18n="引擎后端">' $APP/assets/index.html | grep -q 'id="engineBkSeg" style="width:100%;"' || { echo VC255_HTML_SEG_STACKED_MISSING; exit 1; }
grep -B1 'data-i18n="引擎后端">' $APP/assets/index.html | grep -q 'flex-direction:column' || { echo VC255_HTML_SEG_COLUMN_MISSING; exit 1; }
# vc262: LiteRT 后端去占位 — moeSvcSet 接受 "litert"，.litertlm 模型路由进
# LiteRtEngine（in-process）+ LiteRtServer（:8080 OpenAI 兼容壳）。
# 链位：接 vc255 之后（锚 = vc254 链产物形态，vc255 不触 moeSvcSet/i18n 键）。
python3 $ROOT/patch-vc262-js.py
grep -Fq '_engineBk="moe"===bk?"moe":' $APP/assets/app.js || { echo VC262_SETTER_LITERT_MISSING; exit 1; }
grep -Fq '"litert"===bk?"litert"' $APP/assets/app.js || { echo VC262_SETTER_LITERT_MAP_MISSING; exit 1; }
! grep -Fq 'LiteRT 为占位' $APP/assets/app.js || { echo VC262_PLACEHOLDER_REMAINS_JS; exit 1; }
! grep -Fq 'LiteRT 为占位' $APP/assets/index.html || { echo VC262_PLACEHOLDER_REMAINS_HTML; exit 1; }
grep -Fq '选择推理引擎后端；LiteRT 使用 .litertlm 模型' $APP/assets/index.html && { echo VC271_SETTINGS_HINT_REMAINS; exit 1; }
[ -f $APP/java/com/dawoer/npullm/LiteRtEngine.java ] || { echo VC262_ENGINE_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/LiteRtServer.java ] || { echo VC262_SERVER_MISSING; exit 1; }
grep -Fq 'endsWith(".litertlm")' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC262_ROUTE_MISSING; exit 1; }
grep -Fq 'endsWith(".litertlm")' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC262_PICKER_MISSING; exit 1; }
grep -Fq '"engine", ENGINE_TAG' $APP/java/com/dawoer/npullm/LiteRtServer.java || { echo VC262_HEALTH_ENGINE_MISSING; exit 1; }
grep -Fq 'static String nextDelta' $APP/java/com/dawoer/npullm/LiteRtEngine.java || { echo VC262_DELTA_FN_MISSING; exit 1; }
grep -Fq 'static JSONObject parseChatBody' $APP/java/com/dawoer/npullm/LiteRtServer.java || { echo VC262_PARSE_FN_MISSING; exit 1; }
# vc138: search page UI pass 2 — the port row takes the service-page form (no 保存
# button; saves on change, silent when unchanged), rows tightened, and the 测速
# button inherits the retired save-button (dashed full-width) style.
python3 $ROOT/patch-vc138.py
# vc139: chat max_tokens 1024->8192 + free scrolling while streaming (auto-scroll
# only while the reader is at the bottom; floating jump-to-latest button).
python3 $ROOT/patch-vc139.py
grep -q "npullmMaxtok8192" $APP/assets/app.js || { echo VC139_JS_MIGRATE_MISSING; exit 1; }
grep -q "function chatFollow(" $APP/assets/app.js || { echo VC139_JS_FOLLOW_MISSING; exit 1; }
grep -q "function chatScrollToBottom(" $APP/assets/app.js || { echo VC139_JS_JUMP_MISSING; exit 1; }
grep -q 'id="chatToBottom"' $APP/assets/index.html || { echo VC139_HTML_JUMP_MISSING; exit 1; }
grep -q 'max="8192"' $APP/assets/index.html || { echo VC139_HTML_MAXTOK_MISSING; exit 1; }
! grep -q 'btnWsPortSave' $APP/assets/index.html || { echo VC138_HTML_SAVE_BTN_REMAINS; exit 1; }

# vc141: RAG 知识库（:8082 独立服务）临时入口 —— 搜索页卡片。
# HTML 侧 = apply-vc141-html.py（一次性，已执行；index.html 无 pristine）；
# JS 侧 = patch-vc141.py（I18N 词条 + ragToggle/ragIndex/ragSearch/回调），每次构建重放。
python3 $ROOT/patch-vc141.py $APP/assets/app.js
# vc147: 聊天记忆（chat.db 持久化 + RAG 记忆召回 + 记忆面板）
python3 $ROOT/patch-vc147.py $APP/assets/app.js
# vc149: recall block into user turn - Qwen3.5 non-MTP template raises
# "System message must be at the beginning" on any 2nd system message (vc133
# lesson); merge recall into the current user turn instead of a 2nd system push.
python3 $ROOT/patch-vc149.py $APP/assets/app.js
grep -q '_mr&&(a=_mr+"\\n\\n"+a)' $APP/assets/app.js || { echo VC149_JS_RECALL_USER_TURN_MISSING; exit 1; }
! grep -q '_mr&&s.push({role:"system",content:_mr})' $APP/assets/app.js || { echo VC149_RECALL_SYSTEM_REMAINS; exit 1; }
# vc152: chat 📚 本地知识库注入（docs-only，排除聊天记忆库；并入 user turn；
# 单段<=500字/总量<=1500字/<=3条 预算；气泡显示「📚知识库 N 段」）。
python3 $ROOT/patch-vc152.py $APP/assets/app.js
grep -Fq 'window.memKbBlock=function' $APP/assets/app.js || { echo VC152_JS_KB_BLOCK_MISSING; exit 1; }
grep -Fq '_kb&&(a=_kb+"\n\n"+a)' $APP/assets/app.js || { echo VC152_JS_KB_MERGE_MISSING; exit 1; }
grep -Fq 'ragKbSearchSync' $APP/assets/app.js || { echo VC152_JS_KB_BRIDGE_MISSING; exit 1; }
grep -Fq 'window.kbToggle=function' $APP/assets/app.js || { echo VC152_JS_KB_TOGGLE_MISSING; exit 1; }
grep -Fq 'id="btnKb"' $APP/assets/index.html || { echo VC152_HTML_KB_BTN_MISSING; exit 1; }
# emoji 按钮禁止带 data-i18n-t：applyI18nDom 会把唯一的文本子节点替换成译文
# （vc152 真机实锤：📚 变成三行"本地知识库"，按钮被撑高）
grep -Fq 'id="btnKb" title="本地知识库" onclick="kbToggle()"' $APP/assets/index.html || { echo VC152_HTML_KB_I18N_T_REMAINS; exit 1; }
# vc153: 服务聚合页（tabbar 3 tab + pageServices + 三服务卡开关/地址/Key 指纹 + gotoPage 二级页）
grep -Fq 'id="pageServices"' $APP/assets/index.html || { echo VC153_HTML_SVC_PAGE_MISSING; exit 1; }
grep -Fq 'id="svcInfOn"' $APP/assets/index.html || { echo VC153_HTML_INF_TOGGLE_MISSING; exit 1; }
grep -Fq 'id="svcWsOn"' $APP/assets/index.html || { echo VC153_HTML_WS_TOGGLE_MISSING; exit 1; }
grep -Fq 'id="svcRagOn"' $APP/assets/index.html || { echo VC153_HTML_RAG_TOGGLE_MISSING; exit 1; }
! grep -q 'tabCli' $APP/assets/index.html || { echo VC153_HTML_TABCLI_REMAINS; exit 1; }
python3 $ROOT/patch-vc153.py $APP/assets/app.js
grep -Fq 'function gotoPage(' $APP/assets/app.js || { echo VC153_JS_GOTOPAGE_MISSING; exit 1; }
grep -Fq 'window.svcRagToggle=function' $APP/assets/app.js || { echo VC153_JS_RAG_TOGGLE_MISSING; exit 1; }
grep -Fq 'tabServer:"服务",tabChat:"Chat",tabSettings:"设置"' $APP/assets/app.js || { echo VC153_JS_TABMAP_MISSING; exit 1; }
! grep -q 'tabCli' $APP/assets/app.js || { echo VC153_JS_TABCLI_REMAINS; exit 1; }
grep -Fq 'public String ragKbSearchSync(' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC152_BRIDGE_MISSING; exit 1; }
grep -Fq 'public String searchDocs(' $APP/java/com/dawoer/npullm/rag/RagService.java || { echo VC152_SEARCHDOCS_MISSING; exit 1; }
grep -Fq '"rag_kb_on"' $APP/java/com/dawoer/npullm/rag/RagConfig.java || { echo VC152_CONFIG_KEY_MISSING; exit 1; }
grep -Fq 'CHAT_LIB_URI.equals' $APP/java/com/dawoer/npullm/rag/RagService.java || { echo VC152_CHATLIB_EXCLUDE_MISSING; exit 1; }
grep -Fq '1500' $APP/assets/app.js || { echo VC152_JS_KB_BUDGET_MISSING; exit 1; }

# vc154: 服务页修复（开关可关/整卡跳转/地址复制）+ ragCard+memCard 迁设置页 + Chat 输入区两行
python3 $ROOT/patch-vc154.py $APP/assets/app.js
grep -Fq 'function copySvcAddr(' $APP/assets/app.js || { echo VC154_JS_COPYADDR_MISSING; exit 1; }
grep -Fq 'checked=!0,bridge("stopServer")' $APP/assets/app.js || { echo VC154_JS_STOP_PATH_MISSING; exit 1; }
# vc188: 主动推送卡补复制按钮 -> 6→7（新增服务卡必须同步此处）
[ "$(grep -c 'copySvcAddr(' $APP/assets/index.html)" = "6" ] || { echo VC154_HTML_COPY_BTN_COUNT; exit 1; }
# vc155: 整卡点击撤销 -> 52px 设置按钮(2x) ; 知识库独立二级页 pageRag
grep -Fq 'id="pageRag"' $APP/assets/index.html || { echo VC155_HTML_RAG_PAGE_MISSING; exit 1; }
[ "$(grep -c 'class="svc-gear"' $APP/assets/index.html)" = "7" ] || { echo VC155_HTML_GEAR_COUNT; exit 1; }
# vc187: MCP / outbox 配置搬进二级页 -> 齿轮 5→7
if grep -q 'id="svcInfCard" onclick=\|id="svcWsCard" onclick=\|id="svcRagCard" onclick=' $APP/assets/index.html; then echo VC155_HTML_CARD_CLICK_REMAINS; exit 1; fi
if grep -q 'svc-chev' $APP/assets/index.html; then echo VC155_HTML_CHEV_REMAINS; exit 1; fi
grep -Fq 'width: 52px; height: 52px;' $APP/assets/index.html || { echo VC155_CSS_GEAR_SIZE_MISSING; exit 1; }
if awk '/id="pageSearch"/,/id="pageRag"/' $APP/assets/index.html | grep -q 'id="ragCard"'; then echo VC155_HTML_RAGCARD_STILL_IN_SEARCH; exit 1; fi
# vc156: 调参按钮同规格 + Key 行 "Key：" + RAG 页统一格式（主按钮置底/记忆检索隐藏）
grep -Fq 'class="svc-gear svc-cli"' $APP/assets/index.html || { echo VC156_HTML_CLI_GEAR_MISSING; exit 1; }
grep -Fq 'data-i18n="Key："' $APP/assets/index.html || { echo VC156_HTML_KEY_LABEL_MISSING; exit 1; }
if grep -q 'data-i18n="访问 Key"' $APP/assets/index.html; then echo VC156_HTML_OLD_KEY_LABEL_REMAINS; exit 1; fi
# vc180: 四个 Key 值合并成一条选择器，门禁改锚共用声明
if ! grep -Fq '#svcInfKey, #svcRagKey, #svcSpeechKey, #svcAsrKey, #svcMcpKey { flex: 1; min-width: 0;' $APP/assets/index.html; then echo VC156_CSS_KEY_ALIGN_MISSING; exit 1; fi
grep -Fq 'id="btnRagToggle" onclick="ragToggle()" data-i18n="启动服务"' $APP/assets/index.html || { echo VC156_HTML_RAG_MAIN_BTN_MISSING; exit 1; }
grep -Fq '#btnRagToggle.stop' $APP/assets/index.html || { echo VC156_CSS_RAG_STOP_MISSING; exit 1; }
grep -Fq '<div style="display:none;"><input id="memQ"' $APP/assets/index.html || { echo VC156_HTML_MEMQ_NOT_HIDDEN; exit 1; }
grep -Fq 'bt.textContent=ragOn?T("停止服务"):T("启动服务")' $APP/assets/app.js || { echo VC156_JS_RAG_CTA_MISSING; exit 1; }
grep -Fq '$("svcInfKey").textContent=fp||(keyEnsureCached()?"sk-***":"")' $APP/assets/app.js || { echo VC156_JS_KEY_FP_MISSING; exit 1; }
grep -Fq 'id="chatInputRow" style="flex:none; display:flex; flex-direction:column' $APP/assets/index.html || { echo VC154_HTML_CHAT_TWOROW_MISSING; exit 1; }

# vc157: RAG 门禁（key 自动生成 + 401 + status 入门 + search 排除聊天记忆）+ 库列表/删除 + 服务页对齐
python3 $ROOT/patch-vc157.py $APP/assets/app.js
grep -Fq 'window.ragKeyCopy=function' $APP/assets/app.js || { echo VC157_JS_KEYCOPY_MISSING; exit 1; }
grep -Fq 'window.ragKeyReset=function' $APP/assets/app.js || { echo VC157_JS_KEYRESET_MISSING; exit 1; }
grep -Fq 'function ragMeta(o)' $APP/assets/app.js || { echo VC157_JS_RAGMETA_MISSING; exit 1; }
grep -Fq 'ragMeta(o);' $APP/assets/app.js || { echo VC157_JS_RAGMETA_UNWIRED; exit 1; }
grep -Fq 'id="ragLibs"' $APP/assets/index.html || { echo VC157_HTML_LIBLIST_MISSING; exit 1; }
grep -Fq 'id="btnRagKeyReset"' $APP/assets/index.html || { echo VC157_HTML_KEYROW_MISSING; exit 1; }
grep -Fq '.svc-gear + .svc-gear { margin-left: 0; }' $APP/assets/index.html || { echo VC157_CSS_GEAR_GAP_MISSING; exit 1; }
grep -Fq '.svc-row { display: flex; align-items: center; gap: 10px; }' $APP/assets/index.html || { echo VC157_CSS_ROW_CENTER_MISSING; exit 1; }
grep -Fq 'public static String ensureGateKey(' $APP/java/com/dawoer/npullm/rag/RagConfig.java || { echo VC157_CONFIG_ENSUREKEY_MISSING; exit 1; }
grep -Fq 'public String ragKeyReset(' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC157_BRIDGE_KEYRESET_MISSING; exit 1; }
grep -Fq 'Status.UNAUTHORIZED' $APP/java/com/dawoer/npullm/rag/RagServer.java || { echo VC157_SERVER_401_MISSING; exit 1; }
grep -Fq '"key_fp"' $APP/java/com/dawoer/npullm/rag/RagService.java || { echo VC157_STATUS_KEY_MISSING; exit 1; }
grep -Fq 'includeChat ? allLibIds() : docLibIds()' $APP/java/com/dawoer/npullm/rag/RagService.java || { echo VC157_SEARCH_CHAT_EXCLUDE_MISSING; exit 1; }
grep -Fq 's.setApiKey(RagConfig.ensureGateKey())' $APP/java/com/dawoer/npullm/rag/RagForegroundService.java || { echo VC157_FGS_ENSUREKEY_MISSING; exit 1; }

# vc158: 思考流与正文分流（chat.db/RAG 不再收思维链）+ 服务页知识库 Key 行
python3 $ROOT/patch-vc158.py $APP/assets/app.js
grep -Fq 'window.onChatReasoning=function' $APP/assets/app.js || { echo VC158_JS_REASONING_CB_MISSING; exit 1; }
grep -Fq 'window.copyRagKey=function' $APP/assets/app.js || { echo VC158_JS_COPY_RAGKEY_MISSING; exit 1; }
grep -Fq 'svcRagKeyRow' $APP/assets/app.js || { echo VC158_JS_SVC_RAGKEY_UNWIRED; exit 1; }
grep -Fq '0===String(e).indexOf("[THINKING_ID:")' $APP/assets/app.js || { echo VC158_JS_MARKER_GUARD_MISSING; exit 1; }
grep -Fq 'id="svcRagKeyRow"' $APP/assets/index.html || { echo VC158_HTML_SVC_RAGKEY_MISSING; exit 1; }
grep -Fq 'onclick="copyRagKey()"' $APP/assets/index.html || { echo VC158_HTML_RAGKEY_BTN_UNWIRED; exit 1; }
# vc180: 与推理卡共用一条选择器
if ! grep -Fq '#svcRagKey, #svcSpeechKey, #svcAsrKey, #svcMcpKey { flex: 1; min-width: 0;' $APP/assets/index.html; then echo VC158_CSS_RAGKEY_MISSING; exit 1; fi
grep -Fq 'void onReasoning(String text);' $APP/java/com/dawoer/npullm/ServerChatStreamer.java || { echo VC158_SSE_REASONING_IFACE_MISSING; exit 1; }
grep -Fq 'static String reasoningPiece(' $APP/java/com/dawoer/npullm/ServerChatStreamer.java || { echo VC158_SSE_REASONING_PIECE_MISSING; exit 1; }
grep -Fq 'emitReasoning(rp)' $APP/java/com/dawoer/npullm/ServerChatStreamer.java || { echo VC158_SSE_REASONING_EMIT_MISSING; exit 1; }
grep -Fq 'static void reasoning(String t)' $APP/java/com/dawoer/npullm/BmoeAdapter.java || { echo VC158_BMOE_REASONING_HOOK_MISSING; exit 1; }
grep -Fq 'BmoeAdapter.UiHook.reasoning(t)' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC158_BMOE_REASONING_ROUTE_MISSING; exit 1; }
[ "$(grep -c 'window.onChatReasoning && window.onChatReasoning(' $APP/java/com/dawoer/npullm/MainActivity.java)" = "2" ] || { echo VC158_BRIDGE_REASONING_COUNT; exit 1; }

# vc159: RAG 检索 API 修复（GET/POST 参数对齐 + library_id + file_cap + proto 版本 + drop 存在性）
grep -Fq 'vc159-rag1' $APP/java/com/dawoer/npullm/rag/RagServer.java || { echo VC159_PROTO_MISSING; exit 1; }
grep -Fq 'floatParam(p, "min_score"' $APP/java/com/dawoer/npullm/rag/RagServer.java || { echo VC159_GET_MINSCORE_MISSING; exit 1; }
grep -Fq 'longParam(p, "library_id"' $APP/java/com/dawoer/npullm/rag/RagServer.java || { echo VC159_GET_LIBID_MISSING; exit 1; }
grep -Fq 'svc.search(q, k, min, libId, incChat, fileCap)' $APP/java/com/dawoer/npullm/rag/RagServer.java || { echo VC159_SEARCH6_UNWIRED; exit 1; }
grep -Fq 'boolean includeChat, int fileCap' $APP/java/com/dawoer/npullm/rag/RagService.java || { echo VC159_FILE_CAP_SIG_MISSING; exit 1; }
grep -Fq 'out.put("file_cap", fileCap)' $APP/java/com/dawoer/npullm/rag/RagService.java || { echo VC159_ECHO_MISSING; exit 1; }
grep -Fq 'synchronized boolean libExists(' $APP/java/com/dawoer/npullm/rag/RagStore.java || { echo VC159_LIBEXISTS_MISSING; exit 1; }

# vc163/vc165: 语音页 JS 胶水层 + 下载器下线（vc166 在其后整段重写语音 JS）
python3 $ROOT/patch-vc163.py $APP/assets/app.js
python3 $ROOT/patch-vc165.py $APP/assets/app.js
# vc166/167: 语音双进程（:tts/:asr）+ 模型包导入 + 多模型并存 + 原生播放 + 录音识别
python3 $ROOT/patch-vc166.py $APP/assets/app.js
grep -q 'window.speechRefresh=function' $APP/assets/app.js || { echo VC166_JS_REFRESH_MISSING; exit 1; }
grep -q 'window.svcSpeechToggle=function' $APP/assets/app.js || { echo VC166_JS_SVCTTS_MISSING; exit 1; }
grep -q 'window.svcAsrToggle=function' $APP/assets/app.js || { echo VC166_JS_SVCASR_MISSING; exit 1; }
grep -q 'window.speechImport=function' $APP/assets/app.js || { echo VC166_JS_IMPORT_MISSING; exit 1; }
grep -q 'window.speechPickDir=function' $APP/assets/app.js || { echo VC166_JS_PICKDIR_MISSING; exit 1; }
grep -q 'window.onSpeechPick=function' $APP/assets/app.js || { echo VC166_JS_PICKCB_MISSING; exit 1; }
grep -q 'window.speechModelUse=function' $APP/assets/app.js || { echo VC166_JS_MODELUSE_MISSING; exit 1; }
grep -q 'window.speechTest=function' $APP/assets/app.js || { echo VC166_JS_TEST_MISSING; exit 1; }
grep -q 'window.onSpeechSynth=function' $APP/assets/app.js || { echo VC166_JS_SYNTHCB_MISSING; exit 1; }
grep -q 'window.asrHoldStart=function' $APP/assets/app.js || { echo VC167_JS_REC_MISSING; exit 1; }
grep -q 'window.onSpeechAsr=function' $APP/assets/app.js || { echo VC167_JS_ASRCB_MISSING; exit 1; }
grep -q 'bridge("speechPackPick","tts")' $APP/assets/app.js || { echo VC166_JS_PACK_UNWIRED; exit 1; }
grep -q 'bridge("speechStatus",kind)' $APP/assets/app.js || { echo VC166_JS_STATUS_UNWIRED; exit 1; }
grep -q 'bridge("speechPlay",b.file)' $APP/assets/app.js || { echo VC166_JS_PLAY_UNWIRED; exit 1; }
if grep -q 'speechImportPick\|speechPkgUnpack\|speechPkgStatus' $APP/assets/app.js; then echo VC166_JS_OLD_BRIDGE_REMAINS; exit 1; fi
[ -f $APP/java/com/dawoer/npullm/speech/ModelPackInstaller.java ] || { echo VC166_INSTALLER_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/ModelManifest.java ] || { echo VC166_MANIFEST_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/TtsConfigFactory.java ] || { echo VC166_TTSCFG_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/SpeechPlayer.java ] || { echo VC166_PLAYER_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/SpeechAsr.java ] || { echo VC167_ASR_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/SpeechAsrService.java ] || { echo VC167_ASRSVC_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/SpeechAsrServer.java ] || { echo VC167_ASRSRV_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/SpeechPcm.java ] || { echo VC167_PCM_MISSING; exit 1; }
[ -f $APP/java/com/dawoer/npullm/speech/SpeechRecorder.java ] || { echo VC167_REC_MISSING; exit 1; }
if [ -f $APP/java/com/dawoer/npullm/speech/SpeechModelInstaller.java ]; then echo VC166_OLD_INSTALLER_REMAINS; exit 1; fi
if [ -f $APP/java/com/dawoer/npullm/speech/SpeechModelDownloader.java ]; then echo VC166_DOWNLOADER_REMAINS; exit 1; fi
grep -q 'android:process=":tts"' $APP/AndroidManifest.xml || { echo VC166_MANIFEST_TTS_PROC_MISSING; exit 1; }
grep -q 'android:process=":asr"' $APP/AndroidManifest.xml || { echo VC167_MANIFEST_ASR_PROC_MISSING; exit 1; }
grep -q 'FOREGROUND_SERVICE_MICROPHONE' $APP/AndroidManifest.xml || { echo VC167_MANIFEST_MIC_PERM_MISSING; exit 1; }
grep -q 'public static OfflineTtsConfig build(File root)' $APP/java/com/dawoer/npullm/speech/TtsConfigFactory.java || { echo VC166_TTSCFG_SIG_MISSING; exit 1; }
grep -q 'public static File scanModelRoot(File dir)' $APP/java/com/dawoer/npullm/speech/ModelPackInstaller.java || { echo VC166_SCANROOT_MISSING; exit 1; }
grep -q 'public String speechStatus(final String kind)' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC166_STATUS_BRIDGE_MISSING; exit 1; }
grep -Fq 'id="pageAsr"' $APP/assets/index.html || { echo VC167_HTML_PAGE_MISSING; exit 1; }
grep -Fq 'id="svcAsrCard"' $APP/assets/index.html || { echo VC167_HTML_CARD_MISSING; exit 1; }
grep -Fq 'id="speechModels"' $APP/assets/index.html || { echo VC166_HTML_TTS_MODELS_MISSING; exit 1; }
grep -Fq 'id="btnSpeechImport"' $APP/assets/index.html || { echo VC166_HTML_IMPORT_BTN_MISSING; exit 1; }
if grep -q 'btnSpeechUnpack' $APP/assets/index.html; then echo VC166_HTML_UNPACK_BTN_REMAINS; exit 1; fi
grep -Fq 'id="btnAsrRec"' $APP/assets/index.html || { echo VC167_HTML_REC_BTN_MISSING; exit 1; }

# vc148: bridge-thread freeze fix — wsSpeedTest + reasoningEnd off the JavaBridge
# thread (user report: whole UI frozen like a hang on v1.5.0). Java side = worker
# threads + evalJsStatic callbacks; this patch converts the two sync JS callers.
python3 $ROOT/patch-vc148.py $APP/assets/app.js
grep -q "window.onWsSpeedResult=function" $APP/assets/app.js || { echo VC148_JS_SPEED_CB_MISSING; exit 1; }
grep -q "window.onReasoningEnd=function" $APP/assets/app.js || { echo VC148_JS_RE_END_CB_MISSING; exit 1; }
! grep -q "try { t.join(3500); } catch" $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC148_JOIN_REMAINS; exit 1; }
grep -q "Vc148SpeedWorker" $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC148_WORKER_MISSING; exit 1; }
grep -q 'bridge("chatSave","user",a)' $APP/assets/app.js || { echo VC147_JS_CHATSAVE_USER_MISSING; exit 1; }
grep -q 'bridge("chatSave","assistant",chatBody)' $APP/assets/app.js || { echo VC147_JS_CHATSAVE_BOT_MISSING; exit 1; }
grep -q 'memRecallBlock' $APP/assets/app.js || { echo VC147_JS_RECALL_MISSING; exit 1; }
grep -q 'window.onRagRecall=function' $APP/assets/app.js || { echo VC147_JS_RECALL_CB_MISSING; exit 1; }
grep -q 'id="memCard"' $APP/assets/index.html || { echo VC147_HTML_MEMCARD_MISSING; exit 1; }
grep -q 'ragRecallSync' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC147_BRIDGE_RECALLSYNC_MISSING; exit 1; }
grep -q 'class ChatStore' $APP/java/com/dawoer/npullm/rag/ChatStore.java || { echo VC147_CHATSTORE_MISSING; exit 1; }
grep -q 'id="ragCard"' $APP/assets/index.html || { echo VC141_HTML_CARD_MISSING; exit 1; }
grep -q 'id="btnRagToggle"' $APP/assets/index.html || { echo VC141_HTML_TOGGLE_MISSING; exit 1; }
grep -q 'onclick="ragPickDir()"' $APP/assets/index.html || { echo VC141_HTML_PICKDIR_MISSING; exit 1; }
grep -q 'id="ragHits"' $APP/assets/index.html || { echo VC141_HTML_HITS_MISSING; exit 1; }
grep -q '"知识库 RAG（实验）":"知識庫 RAG（實驗）"' $APP/assets/app.js || { echo VC141_I18N_TW_MISSING; exit 1; }
grep -q '"知识库 RAG（实验）":"Knowledge base' $APP/assets/app.js || { echo VC141_I18N_EN_MISSING; exit 1; }
grep -q 'window.ragToggle=function()' $APP/assets/app.js || { echo VC141_JS_TOGGLE_MISSING; exit 1; }
grep -q 'window.onRagSearch=function(js)' $APP/assets/app.js || { echo VC141_JS_SEARCH_CB_MISSING; exit 1; }
grep -q 'ragStatus' $APP/assets/app.js || { echo VC141_JS_STATUS_MISSING; exit 1; }
grep -q 'id="wsPortIn" type="number" min="1024" max="65535" style="flex:none; user-select:text;"' $APP/assets/index.html || { echo VC138_HTML_PORT_INPUT_MISSING; exit 1; }
grep -q '#btnPick, #btnMoeImport, #btnSpeedTest {' $APP/assets/index.html || { echo VC138_CSS_SPEED_BTN_MISSING; exit 1; }
grep -q '#pageSearch .prow { padding: 6px 2px; }' $APP/assets/index.html || { echo VC138_CSS_ROW_TIGHT_MISSING; exit 1; }
grep -q '_wsPortCur' $APP/assets/app.js || { echo VC138_JS_PORT_CUR_MISSING; exit 1; }
grep -q 'addEventListener("change",function(){wsPortSave()})' $APP/assets/app.js || { echo VC138_JS_PORT_LISTENER_MISSING; exit 1; }
! grep -q 'width:100%;padding:6px' $APP/assets/app.js || { echo VC138_JS_SPEED_INLINE_STYLE_REMAINS; exit 1; }
# vc134: page-structure gate — every top-level page must be a DIRECT child of #pages.
# vc131 ate pageCli's closing </div> while moving engLogFold -> chat/settings/search
# rendered blank inside the hidden pageCli. div-count checks cannot catch this (232=232).
python3 $ROOT/check-page-structure.py $APP/assets/index.html || { echo VC134_PAGES_NOT_FLAT; exit 1; }
# vc135: official-SearXNG schema — unresponsive_engines wired from real failures,
# number_of_results gone, per-result engine stamped, 3-arg SearchResult ctor removed
# (its removal is what forces every construction site to carry an engine id).
grep -q "unresponsive_engines" $APP/java/com/dawoer/npullm/search/SearchServer.java || { echo VC135_UE_MISSING; exit 1; }
grep -q "putPlaceholders" $APP/java/com/dawoer/npullm/search/SearchServer.java || { echo VC135_PLACEHOLDER_MISSING; exit 1; }
! grep -q 'root.put("number_of_results"' $APP/java/com/dawoer/npullm/search/SearchServer.java || { echo VC135_NOR_REMAINS; exit 1; }
grep -q "public final String engine" $APP/java/com/dawoer/npullm/search/SearchService.java || { echo VC135_ENGINE_FIELD_MISSING; exit 1; }
! grep -q "SearchResult(String title, String url, String content)" $APP/java/com/dawoer/npullm/search/SearchService.java || { echo VC135_3ARG_CTOR_REMAINS; exit 1; }
grep -q "suspended: circuit breaker" $APP/java/com/dawoer/npullm/search/SearchService.java || { echo VC135_BREAKER_REASON_MISSING; exit 1; }
grep -q "wsPortGet" $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC133_BRIDGE_MISSING; exit 1; }
grep -q "wsPortSet" $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC133_BRIDGE2_MISSING; exit 1; }
grep -q "window._pub" $APP/assets/app.js || { echo VC132_JS_PUB_MISSING; exit 1; }
grep -q "renderWsAddr" $APP/assets/app.js || { echo VC132_JS_WSADDR_MISSING; exit 1; }
grep -q "classList.toggle(\"on\"" $APP/assets/app.js || { echo VC132_JS_BTNWS_MISSING; exit 1; }
# cliMeta 本就带 /v1 且 127.0.0.1 对 local 模式是事实正确（vc132 决策：不动文案）
grep -q "请求发往 127.0.0.1:" $APP/assets/app.js || { echo VC132_CLIMETA_LOST; exit 1; }
# btnThink 的警示色与更新提醒色是合法保留（vc132 只换 btnWs 三处），按 site 数而非全局数：
grep -o "var(--warn)" $APP/assets/app.js | wc -l | grep -qx "2" || { echo VC132_BTNWS_WARN_REMAINS; exit 1; }
grep -q '"地址":"Address"' $APP/assets/app.js || { echo VC132_I18N_EN_MISSING; exit 1; }
grep -q "wsEngRender" $APP/assets/app.js || { echo VC123_JS_TRANSFORM_FAILED; exit 1; }
grep -q "npullmEngines" $APP/assets/app.js || { echo VC123_LOCALSTORAGE_MISSING; exit 1; }
grep -q "window.onCheckUpdate" $APP/assets/app.js || { echo VC131_JS_TRANSFORM_FAILED; exit 1; }
grep -q "bridge(\"updateCheck\",APP_VER)" $APP/assets/app.js || { echo VC131_UPDCHECK_CALL_MISSING; exit 1; }
grep -q "檢測更新：已是最新" $APP/assets/app.js && { echo VC131_DEAD_KEY_TW_REMAINS; exit 1; }
grep -q "Update check: up to date" $APP/assets/app.js && { echo VC131_DEAD_KEY_EN_REMAINS; exit 1; }
# vc124: speed test + circuit breaker (region + trimmed engines removed vc126)
grep -q "CircuitBreakerTracker" $APP/java/com/dawoer/npullm/search/SearchService.java || { echo VC124_CIRCUIT_BREAKER_MISSING; exit 1; }
grep -q "/speed" $APP/java/com/dawoer/npullm/search/SearchServer.java || { echo VC124_SPEED_ENDPOINT_MISSING; exit 1; }
grep -q "wsSpeedTest" $APP/assets/app.js || { echo VC124_JS_TRANSFORM_FAILED; exit 1; }
grep -q "onWsResult" $APP/assets/app.js || { echo VC122_WEBSEARCH_TRANSFORM_FAILED; exit 1; }
grep -q "wsBaseUrl" $APP/assets/index.html || { echo VC122_HTML_TRANSFORM_FAILED; exit 1; }
! grep -q "bmoeChatStart" $APP/assets/app.js || { echo VC108_BMOE_CHAT_LEAK; exit 1; }
# vc171: Chat 页语音接线 —— 🎤 按住说话(ASR :8085 → 回填输入框) / 🔊 朗读上一条回复(TTS :8084)
# JS 侧包裹 window.onSpeechSynth/onSpeechAsr（带 _chatTts/_chatAsr 意图才走 chat 分支）
python3 $ROOT/patch-vc171.py $APP/assets/app.js
grep -q 'window.chatTtsToggle=function' $APP/assets/app.js || { echo VC171_JS_TTS_MISSING; exit 1; }
grep -q 'window.chatAsrStart=function' $APP/assets/app.js || { echo VC171_JS_ASR_MISSING; exit 1; }
grep -q 'window.chatTtsStop=function' $APP/assets/app.js || { echo VC171_JS_TTSSTOP_MISSING; exit 1; }
grep -q 'window._chatLastBot=chatBody' $APP/assets/app.js || { echo VC171_JS_LASTBOT_MISSING; exit 1; }
grep -q '_cvBound' $APP/assets/app.js || { echo VC171_JS_MICBIND_MISSING; exit 1; }
grep -Fq 'id="btnVoiceAsr"' $APP/assets/index.html || { echo VC171_HTML_ASR_BTN_MISSING; exit 1; }
grep -Fq 'id="btnVoiceTts"' $APP/assets/index.html || { echo VC171_HTML_TTS_BTN_MISSING; exit 1; }
grep -Fq 'onclick="chatTtsToggle()"' $APP/assets/index.html || { echo VC171_HTML_TTS_UNWIRED; exit 1; }
# vc172: 自动播报开关 + 分段合成边合边播（SpeechPlayer 播完回调 → JS 队列接续）
python3 $ROOT/patch-vc172.py $APP/assets/app.js
grep -q 'window._chatAuto=false' $APP/assets/app.js || { echo VC172_JS_AUTO_MISSING; exit 1; }
grep -q 'window.chatTtsToggle=function' $APP/assets/app.js || { echo VC172_JS_TOGGLE_MISSING; exit 1; }
grep -q 'window.onSpeechPlayDone=function' $APP/assets/app.js || { echo VC172_JS_DONE_MISSING; exit 1; }
grep -q 'function _cvSegment' $APP/assets/app.js || { echo VC172_JS_SEGMENT_MISSING; exit 1; }
grep -q 'if(window._chatAuto)window.chatTtsPlayText(chatBody)' $APP/assets/app.js || { echo VC172_JS_ONDONE_MISSING; exit 1; }
grep -q 'setOnCompletionListener' app/src/main/java/com/dawoer/npullm/speech/SpeechPlayer.java || { echo VC172_JAVA_COMPLETION_MISSING; exit 1; }
grep -q 'speechErrMsg' app/src/main/java/com/dawoer/npullm/MainActivity.java || { echo VC172_JAVA_ERRMSG_MISSING; exit 1; }
# vc173: Chat 语音队列状态机重写（显式段号 / 单请求在飞 + 令牌归属 / 单一接续点）+ 首段 20 字
# + VITS 合成线程数按核心数（vc172 写死 2）+ /v1/audio/speech meta 回显 input（诊断/归属校验）
python3 $ROOT/patch-vc173.py $APP/assets/app.js
grep -q 'window._chatQTok' $APP/assets/app.js || { echo VC173_JS_TOKEN_MISSING; exit 1; }
grep -q 'window._chatQKill=function' $APP/assets/app.js || { echo VC173_JS_KILL_MISSING; exit 1; }
grep -q 'window._chatQGo=function' $APP/assets/app.js || { echo VC173_JS_GO_MISSING; exit 1; }
grep -q 'window._chatQInTok' $APP/assets/app.js || { echo VC173_JS_INFLIGHT_MISSING; exit 1; }
grep -q 'var FIRST=20,NEXT=50' $APP/assets/app.js || { echo VC173_JS_FIRST20_MISSING; exit 1; }
grep -q 'window.onSpeechPlayDone=function' $APP/assets/app.js || { echo VC173_JS_DONE_MISSING; exit 1; }
if grep -q 'window._chatQPreSynth' $APP/assets/app.js; then echo VC173_JS_OLD_STATE_LEFT; exit 1; fi
# vc174: 流式边播——onChatChunk 喂缓冲切段入队，首段随模型吐字早出声
python3 $ROOT/patch-vc174.py $APP/assets/app.js
grep -q 'window._chatStreamFeed=function' $APP/assets/app.js || { echo VC174_JS_FEED_MISSING; exit 1; }
grep -q 'window._chatStreamFlush=function' $APP/assets/app.js || { echo VC174_JS_FLUSH_MISSING; exit 1; }
grep -q 'window._chatStreamPush=function' $APP/assets/app.js || { echo VC174_JS_PUSH_MISSING; exit 1; }
grep -q 'if(window._chatStreamDone){window._chatStreamDone=!1;return;}' $APP/assets/app.js || { echo VC174_JS_ONDONE_GATE_MISSING; exit 1; }
grep -q 'window._chatStreamKill();' $APP/assets/app.js || { echo VC174_JS_STOP_WIRED; exit 1; }
grep -q 'window._chatStreamBuf="",window._chatStreamOn=!1' $APP/assets/app.js || { echo VC174_JS_SEND_RESET_MISSING; exit 1; }
if grep -q 'window._chatQNext' $APP/assets/app.js; then echo VC173_JS_OLD_NEXT_LEFT; exit 1; fi
grep -q 'ttsThreads()' app/src/main/java/com/dawoer/npullm/speech/TtsConfigFactory.java || { echo VC173_JAVA_THREADS_MISSING; exit 1; }
grep -q 'o.put("input", text)' app/src/main/java/com/dawoer/npullm/speech/SpeechServer.java || { echo VC173_JAVA_META_INPUT_MISSING; exit 1; }
grep -q 'Log.i("PoTts"' app/src/main/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC173_JAVA_TTS_LOG_MISSING; exit 1; }
# vc256 (WP4-A): TTS 播报连贯性第一批——分段合并加大 + 喂句阈值提高；
# Java 侧 vc243 动态超时移植 + 引擎空闲释放 5min→15min。
python3 $ROOT/patch-vc256-js.py
grep -q 'var FIRST=24,NEXT=90;' $APP/assets/app.js || { echo VC256_SEG_CAP_MISSING; exit 1; }
grep -q 'if(cut>=24){head=buf.slice(0,cut+1);' $APP/assets/app.js || { echo VC256_FEED_THRESHOLD_MISSING; exit 1; }
grep -q 'buf.length>=90){head=buf.slice(0,90);' $APP/assets/app.js || { echo VC256_FEED_HARDCUT_MISSING; exit 1; }
grep -q 'ttsTimeoutMs = Math.max(120000, text.length() \* 2000);' app/src/main/java/com/dawoer/npullm/MainActivity.java || { echo VC256_TTS_TIMEOUT_MISSING; exit 1; }
grep -q '15L \* 60 \* 1000' app/src/main/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC256_TTS_IDLE15_MISSING; exit 1; }
! grep -q 'asciiEscapeJson(b.toString()), key, 90000' app/src/main/java/com/dawoer/npullm/MainActivity.java || { echo VC256_TTS_90S_REMAINS; exit 1; }
# vc257 (WP4-B): TTS 治本——:tts 进程内 AudioTrack 连续 PCM 流式播报。
# JS 改 append/status/stop 单通道（epoch 代次防竞态）；Java 新 SpeechStreamPlayer
# （generateWithCallback 流式 + 段首尾静音裁剪/淡入淡出，可中断 ≤300ms）。
python3 $ROOT/patch-vc257-js.py
grep -q 'bridge("speechStreamAppend",String(window._cvEpoch)' $APP/assets/app.js || { echo VC257_JS_APPEND_MISSING; exit 1; }
grep -q 'bridge("speechStreamStatus")' $APP/assets/app.js || { echo VC257_JS_STATUS_MISSING; exit 1; }
grep -q 'bridge("speechStreamStop")' $APP/assets/app.js || { echo VC257_JS_STOP_MISSING; exit 1; }
grep -q 'window._cvPoll=function' $APP/assets/app.js || { echo VC257_JS_POLL_MISSING; exit 1; }
grep -q 'public static String append(Context c, long epoch' app/src/main/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC257_EPOCH_APPEND_MISSING; exit 1; }
grep -q 'generateWithCallback' app/src/main/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC257_STREAM_SYNTH_MISSING; exit 1; }
grep -q 'static final class StreamCb implements kotlin.jvm.functions.Function1' app/src/main/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC257_STREAM_CB_NAMED_MISSING; exit 1; }
grep -q 'class SpeechStreamPlayer' app/src/main/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC257_PLAYER_MISSING; exit 1; }
if grep -Eq 'new (kotlin\.jvm\.functions\.)?Function1' app/src/main/java/com/dawoer/npullm/speech/*.java; then echo VC257_ANON_CB_FORBIDDEN; exit 1; fi
grep -q '"/v1/audio/stream/append"' app/src/main/java/com/dawoer/npullm/speech/SpeechServer.java || { echo VC257_SRV_APPEND_MISSING; exit 1; }
grep -q '"/v1/audio/stream/stop"' app/src/main/java/com/dawoer/npullm/speech/SpeechServer.java || { echo VC257_SRV_STOP_MISSING; exit 1; }
grep -q 'speechStreamAppend(final String epoch, final String text)' app/src/main/java/com/dawoer/npullm/MainActivity.java || { echo VC257_BRIDGE_EPOCH_MISSING; exit 1; }
# vc259: bridge 参数个数必须与 Java @JavascriptInterface 签名一致（vc257 多传 "" 导致
# WebView 反射找不到方法 → chat 页静默无声；TTS 服务页走 speechSynth 不受影响）
if grep -Eq 'speechStreamAppend"[^)]*\),\"\"\)' $APP/assets/app.js; then echo VC259_BRIDGE_EXTRA_ARG; exit 1; fi
if grep -Fq 'speechStreamAppend",String(window._cvEpoch),segs[si],"")' $APP/assets/app.js || \
   grep -Fq 'speechStreamAppend",String(window._cvEpoch),seg,"")' $APP/assets/app.js; then
  echo VC259_BRIDGE_EXTRA_ARG_LITERAL; exit 1; fi
# vc260: 流式播报保序+不丢段（桥调用串行队列 / worker 轨道私有 / 退场判定入 LOCK）
grep -q 'STREAM_SER =' app/src/main/java/com/dawoer/npullm/MainActivity.java || { echo VC260_SER_EXEC_MISSING; exit 1; }
if grep -Fq 'new Thread(new SpeechStreamTask(' app/src/main/java/com/dawoer/npullm/MainActivity.java; then echo VC260_THREAD_PER_APPEND_REGRESSED; exit 1; fi
grep -q 'private AudioTrack tr;' app/src/main/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC260_PER_WORKER_TRACK_MISSING; exit 1; }
if grep -q 'private static AudioTrack track;' app/src/main/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java; then echo VC260_STATIC_TRACK_REGRESSED; exit 1; fi
grep -q 'if (!pend.isEmpty()) {' app/src/main/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC260_EXIT_LOCK_CHECK_MISSING; exit 1; }
grep -q 'var pending=!!window._chatStreamOn' $APP/assets/app.js || { echo VC260_POLL_PENDING_MISSING; exit 1; }
# vc175: 服务端 charset 兜底 + ASR 音频魔数门
grep -q 'charset=UTF-8' app/src/main/java/com/dawoer/npullm/speech/SpeechServer.java || { echo VC175_TTS_CHARSET_MISSING; exit 1; }
grep -q 'charset=UTF-8' app/src/main/java/com/dawoer/npullm/speech/SpeechAsrServer.java || { echo VC175_ASR_CHARSET_MISSING; exit 1; }
grep -q 'static boolean looksLikeAudio(' app/src/main/java/com/dawoer/npullm/speech/SpeechAsrServer.java || { echo VC175_ASR_MAGIC_MISSING; exit 1; }

# vc177: UI 对齐（TTS/ASR 二级页=RAG 语法）+ 服务页 TTS/ASR 判活修复(alive) + 多语言补全 + Chat 📎 常显
python3 $ROOT/patch-vc177-js.py $APP/assets/app.js
grep -q "sk-tts-" $APP/assets/app.js || { echo VC177_JS_TTS_KEY_PREFIX_MISSING; exit 1; }
grep -q "sk-asr-" $APP/assets/app.js || { echo VC177_JS_ASR_KEY_PREFIX_MISSING; exit 1; }
grep -q "checked=_saRun" $APP/assets/app.js || { echo VC177_JS_ASR_REFRESH_MISSING; exit 1; }
grep -q "speechStatus\",\"tts\"" $APP/assets/app.js || { echo VC177_JS_TTS_KIND_MISSING; exit 1; }
grep -q 't.style.display="inline-block"}},3e3' $APP/assets/app.js || { echo VC177_JS_ATTACH_ALWAYS_MISSING; exit 1; }
grep -q "語音播報已關閉" $APP/assets/app.js || { echo VC177_I18N_TW_MISSING; exit 1; }
grep -q "Voice playback off" $APP/assets/app.js || { echo VC177_I18N_EN_MISSING; exit 1; }
grep -Fq "#pageRag, #pageSpeech, #pageAsr" $APP/assets/index.html || { echo VC177_HTML_SPEECH_CSS_MISSING; exit 1; }
grep -Fq "#btnSpeechToggle.stop, #btnAsrToggle.stop" $APP/assets/index.html || { echo VC177_HTML_STOP_CSS_MISSING; exit 1; }
python3 - <<'PYG'
h = open("app/src/main/assets/index.html", encoding="utf-8").read()
def gear(btn):
    i = h.find("id=\"" + btn + "\"")
    a = h.find("<path d=", i); b = h.find("</svg>", i)
    return h[a:b]
if gear("btnSvcASRCfg") != gear("btnSvcSpeechCfg"):
    print("VC177_HTML_ASR_GEAR_BROKEN"); raise SystemExit(1)
PYG
grep -Fq "id=\"btnSpeechToggle\" onclick=\"speechToggle()\" data-i18n-t" $APP/assets/index.html || { echo VC177_HTML_TTS_TOGGLE_I18N_MISSING; exit 1; }
grep -Fq "id=\"btnAsrToggle\" onclick=\"asrToggle()\" data-i18n-t" $APP/assets/index.html || { echo VC177_HTML_ASR_TOGGLE_I18N_MISSING; exit 1; }
# vc178: TTS/ASR 二级页按钮组满宽（导入/选文件夹、试听/停止 对半分）+ 按住说话整行加高
# + 启停按钮真正挂 .stop 暗红态（vc177 只加了 CSS，没人挂类）
python3 $ROOT/patch-vc178-js.py $APP/assets/app.js
# vc179 (GitHub issue #8): ①NPU/MTP 档 KV q4_0 钳制（HTP 无 q4_0 set_rows → exit 134）
# ②顶部状态胶囊 pillSync() 以 getStatus 真值对齐（冷启接管在跑的 FGS 不再卡在 off）
# ③六个二级页返回：pageBack() + HTML 返回箭头 + MainActivity.onBackPressed 派发
python3 $ROOT/patch-vc179.py $APP/assets/app.js
python3 $ROOT/patch-vc180.py $APP/assets/app.js
python3 $ROOT/patch-vc181-js.py $APP/assets/app.js
python3 $ROOT/patch-vc182-js.py $APP/assets/app.js
python3 $ROOT/patch-vc184-js.py $APP/assets/app.js
python3 $ROOT/patch-vc185-js.py $APP/assets/app.js
python3 $ROOT/patch-vc187-js.py $APP/assets/app.js

# vc188: 服务页「主动推送」卡与其它服务卡同格式（一行地址+复制）；统计明细只进二级页「状态」
python3 $ROOT/patch-vc188-js.py $APP/assets/app.js
# vc189: outbox 唤醒 Key 输入（8T API_SERVER_KEY），此前无处可填 -> /v1/runs 恒 401
python3 $ROOT/patch-vc189-js.py $APP/assets/app.js
# vc190: MCP key 重置（空壳→真实现，两段式）+ 主动推送卡副标题直显 待投/已投/唤醒
python3 $ROOT/patch-vc190-js.py $APP/assets/app.js
# vc192: MCP 二级页工具测试台（预置 9 个动作 + 按 schema 动态表单 + 图片结果）
python3 $ROOT/patch-vc192-html.py $APP/assets/index.html
python3 $ROOT/patch-vc192b.py $APP/assets/index.html
# vc197: chat 工具循环 + 语义化设置工具（JS: 工具档开关+tools 注入；HTML: 🛠 按钮）
python3 $ROOT/apply-vc197-html.py $APP/assets/index.html
python3 $ROOT/patch-vc197.py $APP/assets/app.js
# vc199: 工具档三断点修复（JS 字符串 tools / onChatTool 显示 / Java OpenAI 包装 + --jinja）
python3 $ROOT/patch-vc199.py $APP/assets/app.js
# vc201: 工具档开关 toast 报真实工具数/失败原因（空表不再静默）
python3 $ROOT/patch-vc201.py $APP/assets/app.js
# vc208: 通知汇总管道（三态/周期/定量/立即汇总）UI
python3 $ROOT/patch-vc208.py $APP/assets/app.js

# vc214: 通知汇总设置/汇总卡分离 + 周期关 + 定量10 + 管道文案(Hermes Agent/Both)
#        + 白名单按服务态显隐 + 本地管道自动启停推理服务（默认关）
python3 $ROOT/patch-vc214-html.py
python3 $ROOT/patch-vc214-js.py $APP/assets/app.js
python3 $ROOT/patch-vc214-java.py

# vc215: 删「汇总时自动启停推理服务」；Chat 冷启动新会话 + 工具档着色固化；
#        MCP/主动推送二级页与其它子服务页同款；设置页官网链接 + 关于页 GitHub 打星
python3 $ROOT/apply-vc215-html.py
python3 $ROOT/patch-vc215.py $APP/assets/app.js
python3 $ROOT/patch-vc215-java.py

# vc216: 二级页返回键 + 全量多语言（词条合并后置重绘）+ 与子服务页同款按钮
#        + 删主动推送提示句 + 设置页 GitHub 打星移到使用说明
python3 $ROOT/patch-vc216-html.py
python3 $ROOT/patch-vc216.py $APP/assets/app.js
python3 $ROOT/patch-vc216-java.py
# vc217: 补 vc216 漏掉的词条（MCP 服务/主动推送/Key：/汇总长说明）
python3 $ROOT/patch-vc217.py $APP/assets/app.js
python3 $ROOT/patch-vc217-java.py

# vc218: 通知汇总定时触发解耦（AlarmManager 精确闹钟 + 入库定量即时路径）+ 状态行「闹钟」
python3 $ROOT/patch-vc218.py $APP/assets/app.js

# vc219: 微信式聊天记录（chat.db v2 分段 + 冷启动回填 + assistant 落库 bug 修复 + 新对话分隔卡）
python3 $ROOT/apply-vc219-html.py
python3 $ROOT/patch-vc219.py $APP/assets/app.js

# vc220: 新对话先拉起推理服务（未运行则自动启动，起不来不开新段）+ 主动推送「清空待投递」
python3 $ROOT/apply-vc220-html.py $APP/assets/index.html
python3 $ROOT/patch-vc220.py $APP/assets/app.js

# vc264: 上下文档位改版（删 2K/4K，加 128K/256K，默认 8K）+ 迁移白名单 + ctxWarn + LiteRT ctx
python3 $ROOT/apply-vc264-html.py $APP/assets/index.html
python3 $ROOT/patch-vc264.py $APP/assets/app.js
grep -Fq 'data-ctx="262144">256K<' $APP/assets/index.html || { echo VC264_HTML_256K_MISSING; exit 1; }
grep -Fq 'data-ctx="131072">128K<' $APP/assets/index.html || { echo VC264_HTML_128K_MISSING; exit 1; }
! grep -q 'data-ctx="2048"' $APP/assets/index.html || { echo VC264_HTML_2K_REMAINS; exit 1; }
! grep -q 'data-ctx="4096"' $APP/assets/index.html || { echo VC264_HTML_4K_REMAINS; exit 1; }
grep -Fq 'data-ctx="8192" class="active"' $APP/assets/index.html || { echo VC264_HTML_DEFAULT8K_MISSING; exit 1; }
grep -Fq '[8192,16384,32768,65536,131072,262144].some' $APP/assets/app.js || { echo VC264_JS_CTX_WHITELIST_MISSING; exit 1; }
grep -Fq 'function ctxWarnUpdate()' $APP/assets/app.js || { echo VC264_JS_CTXWARN_MISSING; exit 1; }
! grep -Fq '65536===ctxSize&&"mtp"' $APP/assets/app.js || { echo VC264_JS_MTP_GUARD_REMAINS; exit 1; }
grep -Fq 'public String ctxProbe(' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC264_BRIDGE_CTXPROBE_MISSING; exit 1; }
grep -Fq '".context_length"' $APP/java/com/dawoer/npullm/GgufProbe.java || { echo VC264_GGUF_CONTEXT_LEN_MISSING; exit 1; }
grep -Fq 'ctxSize > 0 ? Integer.valueOf(ctxSize) : null' $APP/java/com/dawoer/npullm/LiteRtEngine.java || { echo VC264_LITERT_MAXTOKENS_MISSING; exit 1; }
grep -Fq 'new LiteRtBoot(this, modelPath, newPort, fKey, fThreads, ctxSize)' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC264_LITERT_BOOT_CTX_MISSING; exit 1; }

# ---- vc269: LiteRT 后端选择（GPU/NPU/CPU）—— C 批 GPU→NPU ----
python3 $ROOT/apply-vc269-html.py $APP/assets/index.html
python3 $ROOT/patch-vc269-js.py $APP/assets/app.js
grep -Fq 'id="liteRtBkSeg"' $APP/assets/index.html || { echo VC269_HTML_SEG_MISSING; exit 1; }
grep -Fq 'id="liteRtBkSeg"' $APP/assets/index.html || { echo VC269_HTML_SEG_MISSING2; exit 1; }
grep -Fq 'localStorage.setItem("npullmLiteRtBackend"' $APP/assets/app.js || { echo VC269_JS_LS_MISSING; exit 1; }
grep -Fq 'bridge("liteRtBackendSet",k)' $APP/assets/app.js || { echo VC269_JS_BRIDGE_MISSING; exit 1; }
grep -o 'data-lbk' $APP/assets/app.js | wc -l | grep -q '^2$' || { echo VC269_JS_LBK_COUNT_WRONG; exit 1; }
grep -Fq 'public String liteRtBackendSet(' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC269_BRIDGE_MISSING; exit 1; }
grep -Fq 'public static String normalizeBackendKind(String kind)' $APP/java/com/dawoer/npullm/LiteRtEngine.java || { echo VC269_NORMALIZE_MISSING; exit 1; }
grep -Fq 'new Backend.NPU(nativeLibDir == null ? "" : nativeLibDir)' $APP/java/com/dawoer/npullm/LiteRtEngine.java || { echo VC269_NPU_DIR_MISSING; exit 1; }

# ---- vc270: NPU 档隐藏 + LiteRT 后端段搬推理服务页 + 引擎档位行 + 砍 ctxProbe ----
python3 $ROOT/apply-vc270-html.py $APP/assets/index.html
python3 $ROOT/patch-vc270-js.py $APP/assets/app.js
grep -Fq 'id="rowLiteRtBk"' $APP/assets/index.html || { echo VC270_HTML_SEG_ROW_MISSING; exit 1; }
grep -Fq 'data-lbk="npu"' $APP/assets/index.html && { echo VC270_HTML_SEG_NPU_REMAINS; exit 1; }
grep -c 'data-lbk=' $APP/assets/index.html | grep -q '^2$' || { echo VC270_HTML_SEG_BTNS_WRONG; exit 1; }
grep -Fq 'rowLiteRtBk' $APP/assets/app.js || { echo VC270_JS_SEG_TOGGLE_MISSING; exit 1; }

# ---- vc271: 引擎后端三档搬引擎卡 + LiteRT 段并入引擎卡 + 撤档位行 ----
python3 $ROOT/apply-vc271-html.py $APP/assets/index.html
python3 $ROOT/patch-vc271-js.py $APP/assets/app.js
grep -c 'id="engineBkSeg"' $APP/assets/index.html | grep -q '^1$' || { echo VC271_ENGBKSEG_COUNT_WRONG; exit 1; }
grep -Fq 'id="svcInfEng"' $APP/assets/index.html && { echo VC271_HTML_ENG_ROW_REMAINS; exit 1; }
grep -Fq 'svcSetText("svcInfEng"' $APP/assets/app.js && { echo VC271_JS_ENG_ROW_REMAINS; exit 1; }
grep -Fq 'data-i18n="LiteRT 后端"' $APP/assets/index.html && { echo VC271_LRT_LABEL_REMAINS; exit 1; }
grep -Fq 'LiteRT 引擎的执行后端' $APP/assets/index.html && { echo VC271_LRT_HINT_REMAINS; exit 1; }
grep -Fq '选择推理引擎后端；LiteRT 使用' $APP/assets/index.html && { echo VC271_SETTINGS_HINT_REMAINS; exit 1; }
grep -Fq 'renderMoeEngine();if(!_bmoeOn)' $APP/assets/app.js || { echo VC271_BOOT_RENDER_MISSING; exit 1; }
grep -Fq 'style.display=_lt?"":"none"' $APP/assets/app.js || { echo VC271_RENDER_LRT_MISSING; exit 1; }
python3 $ROOT/check-page-structure.py $APP/assets/index.html || { echo VC271_PAGES_NOT_FLAT; exit 1; }

# ---- vc272: 上下文行恒显示（litertlm 不再隐藏 rowCtx）----
python3 $ROOT/patch-vc272-js.py $APP/assets/app.js
# vc274: vc273 的 JS 半截补丁此前从未接入链（APK 里没有 PoTts push fail / error 判定）
python3 $ROOT/patch-vc273-js.py $APP/assets/app.js
grep -Fq 'PoTts push fail' $APP/assets/app.js || { echo VC273_JS_FAIL_LOG_MISSING; exit 1; }
grep -Fq 'bridge:' $APP/assets/app.js || { echo VC273_JS_BRIDGE_MARK_MISSING; exit 1; }
grep -Fq 'catch(err){sr=' $APP/assets/app.js || { echo VC273_JS_OLD_CATCH_REMAINS; exit 1; }
grep -Fq 'setWebChromeClient(new PoWebChrome())' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC274_JS_CONSOLE_BRIDGE_MISSING; exit 1; }
grep -Fq 'js console [' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC274_CONSOLE_LOG_MISSING; exit 1; }
grep -Fq '"stream route=queue epoch="' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC274_ROUTE_LOG_MISSING; exit 1; }
grep -Fq '"stream route=new epoch="' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC274_ROUTE2_LOG_MISSING; exit 1; }
grep -Fq '"stream emit drop write="' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC274_EMIT_DROP_LOG_MISSING; exit 1; }
grep -Fq '"stream emit drop track="' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC274_EMIT_DROP2_LOG_MISSING; exit 1; }
grep -Fq '"stream play seg="' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC274_PLAY_LOG_MISSING; exit 1; }
grep -Fq '"stream exit reason="' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC274_EXIT_LOG_MISSING; exit 1; }
# vc275: sherpa 回调返回值语义（1=继续 0=停止）+ drain 停滞兜底
grep -Fq 'return abort ? 0 : 1;' $APP/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC275_CB_SEMANTICS_MISSING; exit 1; }
grep -Fq 'if (abort.get()) return streamCallbackReturn(true);' $APP/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC275_CB_ABORT_WIRING_MISSING; exit 1; }
grep -Fq 'return streamCallbackReturn(false);                   // 1 = 继续生成下一批' $APP/java/com/dawoer/npullm/speech/SpeechTts.java || { echo VC275_CB_CONTINUE_WIRING_MISSING; exit 1; }
grep -Fq '非 0 = 停止生成' $APP/java/com/dawoer/npullm/speech/SpeechTts.java && { echo VC275_OLD_CB_COMMENT_REMAINS; exit 1; }
grep -Fq 'lastHeadMs != 0 && now - lastHeadMs > 400' $APP/java/com/dawoer/npullm/speech/SpeechStreamPlayer.java || { echo VC275_DRAIN_STAGNANT_MISSING; exit 1; }
grep -Fq 'rc.style.display=lit' $APP/assets/app.js && { echo VC272_CTX_HIDE_REMAINS; exit 1; }
grep -Fq 'rowCtx' $APP/assets/app.js || { echo VC272_ROWCTX_MISSING; exit 1; }
! grep -Fq 'setTimeout(ctxProbe,200)' $APP/assets/app.js || { echo VC270_JS_CTXPROBE_CALL_REMAINS; exit 1; }
! grep -Fq 'bridge("ctxProbe"' $APP/assets/app.js || { echo VC270_JS_CTXPROBE_REMAINS; exit 1; }
grep -Fq 'normalizeBackendKind' $APP/java/com/dawoer/npullm/LiteRtEngine.java || { echo VC270_NORMALIZE_MISSING; exit 1; }
grep -Fq 'LiteRtEngine.readBackendKind(m.ctx.getFilesDir())' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC269_BOOT_BACKEND_MISSING; exit 1; }
grep -Fq 'nativeLibraryDir' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC269_BOOT_NATIVEDIR_MISSING; exit 1; }
! grep -Fq 'load(modelPath, "cpu", threads, ctxSize,' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC269_CPU_HARDCODED_REMAINS; exit 1; }


# ---- vc217 门禁 ----
grep -Fq '失敗不消費，下輪補發。' $APP/assets/app.js || { echo VC217_JS_I18N_PATCH_MISSING; exit 1; }
grep -Fq '"MCP service"' $APP/assets/app.js || { echo VC217_JS_MCP_SERVICE_EN_MISSING; exit 1; }
grep -Fq '"Proactive push"' $APP/assets/app.js || { echo VC217_JS_PUSH_EN_MISSING; exit 1; }
grep -Fq '"MCP 服務"' $APP/assets/app.js || { echo VC217_JS_MCP_SERVICE_TW_MISSING; exit 1; }
grep -Fq "\"vc$VC-mcp4\"" $APP/java/com/dawoer/npullm/mcp/McpServer.java || { echo VC217_PROTO_TAG_STALE; exit 1; }

# ---- vc220 门禁：新对话自动起服（起不来不开段） + 清空待投递（pending+failed） ----
grep -Fq 'vc220: 服务未运行先拉起' $APP/assets/app.js || { echo VC220_JS_SEGNEW_AUTOSTART_MISSING; exit 1; }
grep -Fq 'doStart({modelPath:model.path' $APP/assets/app.js || { echo VC220_JS_SEGNEW_START_CALL_MISSING; exit 1; }
grep -Fq '推理服务启动失败，请到「服务」页查看' $APP/assets/app.js || { echo VC220_JS_SEGNEW_FAIL_NO_SEG_MISSING; exit 1; }
grep -Fq 'window.outboxClear=function' $APP/assets/app.js || { echo VC220_JS_OUTBOX_CLEAR_MISSING; exit 1; }
grep -Fq '"Clear pending"' $APP/assets/app.js || { echo VC220_JS_CLEAR_EN_MISSING; exit 1; }
grep -Fq '"清空待投遞"' $APP/assets/app.js || { echo VC220_JS_CLEAR_TW_MISSING; exit 1; }
grep -Fq 'id="btnOutboxClear"' $APP/assets/index.html || { echo VC220_HTML_CLEAR_BTN_MISSING; exit 1; }
grep -Fq 'public String mcpOutboxClear()' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC220_BRIDGE_CLEAR_MISSING; exit 1; }
grep -Fq 'public static synchronized int clearPending(Context ctx)' $APP/java/com/dawoer/npullm/mcp/outbox/OutboxStore.java || { echo VC220_STORE_CLEAR_MISSING; exit 1; }
grep -A12 'vc220：清空待投递' $APP/java/com/dawoer/npullm/mcp/outbox/OutboxStore.java | grep -Fq 'ST_PENDING, ST_FAILED' || { echo VC220_STORE_CLEAR_STATES_WRONG; exit 1; }
if grep -Fq 'PROTO_TAG = "vc219-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC220_PROTO_TAG_STALE; exit 1; fi

# ---- vc218 门禁：定时闹钟与 OutboxWorker 循环解耦 + 入库定量即时路径 ----
NAR=$APP/java/com/dawoer/npullm/mcp/notif/NotifAlarmReceiver.java
NRN=$APP/java/com/dawoer/npullm/mcp/notif/NotifRunner.java
NPL=$APP/java/com/dawoer/npullm/mcp/notif/NotifPipeline.java
NCOLL=$APP/java/com/dawoer/npullm/mcp/access/NotificationCollector.java
NOWK=$APP/java/com/dawoer/npullm/mcp/outbox/OutboxWorker.java
[ -f "$NAR" ] || { echo VC218_RECEIVER_FILE_MISSING; exit 1; }
grep -Fq 'NotifRunner.onAlarm' "$NAR" || { echo VC218_RECEIVER_NOT_WIRED; exit 1; }
grep -Fq 'android:name="com.dawoer.npullm.mcp.notif.NotifAlarmReceiver"' $APP/AndroidManifest.xml || { echo VC218_RECEIVER_NOT_DECLARED; exit 1; }
grep -A8 'vc218: 通知汇总的定时闹钟入口' $APP/AndroidManifest.xml | grep -Fq 'android:process=":mcp"' || { echo VC218_RECEIVER_WRONG_PROCESS; exit 1; }
grep -Fq 'setExactAndAllowWhileIdle' "$NRN" || { echo VC218_EXACT_ALARM_MISSING; exit 1; }
grep -Fq 'canScheduleExactAlarms' "$NRN" || { echo VC218_EXACT_FALLBACK_MISSING; exit 1; }
grep -Fq 'public static void scheduleNext' "$NRN" || { echo VC218_SCHEDULE_MISSING; exit 1; }
grep -Fq 'pushAsync(ctx, "quant")' "$NRN" || { echo VC218_QUANT_INLINE_MISSING; exit 1; }
grep -Fq 'NotifRunner.scheduleNext' "$NCOLL" || { echo VC218_CONNECT_RESCHEDULE_MISSING; exit 1; }
grep -Fq 'nextAlarmTs' "$NPL" || { echo VC218_NEXT_ALARM_MATH_MISSING; exit 1; }
grep -Fq 'next_alarm_ts' "$NRN" || { echo VC218_STATUS_FIELD_MISSING; exit 1; }
grep -Fq 'vc218: 定时闹钟' $APP/assets/app.js || { echo VC218_JS_ALARM_PATCH_MISSING; exit 1; }
grep -Fq 'next_alarm_ts' $APP/assets/app.js || { echo VC218_JS_ALARM_FIELD_UNUSED; exit 1; }
grep -Fq 'NotifRunner.tick' "$NOWK" || { echo VC218_TICK_FALLBACK_REMOVED; exit 1; }

# ---- vc219 门禁：聊天记录永久化（DB v2 ALTER 迁移 + 分段 + 回填 + 落库修复） ----
CS=$APP/java/com/dawoer/npullm/rag/ChatStore.java
MA=$APP/java/com/dawoer/npullm/MainActivity.java
grep -Fq 'private static final int VERSION = 2;' "$CS" || { echo VC219_SCHEMA_V2_MISSING; exit 1; }
grep -Fq 'ALTER TABLE msg ADD COLUMN seg' "$CS" || { echo VC219_ALTER_MIGRATION_MISSING; exit 1; }
if grep -A4 'public void onUpgrade' "$CS" | grep -Fq 'DROP TABLE'; then echo VC219_UPGRADE_DROPS_DATA; exit 1; fi
grep -Fq 'public synchronized long segStart(String cid, String infoJson)' "$CS" || { echo VC219_SEGSTART_MISSING; exit 1; }
grep -Fq 'public synchronized String page(String cid, long beforeId, int limit)' "$CS" || { echo VC219_PAGE_MISSING; exit 1; }
grep -Fq 'ESCAPE' "$CS" || { echo VC219_SEARCH_ESCAPE_MISSING; exit 1; }
grep -Fq 'public long chatSave(final String role, final String content, final String segStr)' "$MA" || { echo VC219_CHATSAVE_SEG_MISSING; exit 1; }
grep -Fq 'public long chatSegStart(final String infoJson)' "$MA" || { echo VC219_SEGSTART_BRIDGE_MISSING; exit 1; }
grep -Fq 'public String chatPage(final String beforeId, final String limit)' "$MA" || { echo VC219_PAGE_BRIDGE_MISSING; exit 1; }
grep -Fq 'window.chatBoot=function' $APP/assets/app.js || { echo VC219_JS_BOOT_MISSING; exit 1; }
grep -Fq 'window.chatLoadEarlier=function' $APP/assets/app.js || { echo VC219_JS_PAGING_MISSING; exit 1; }
grep -Fq 'window.chatSegNew=function' $APP/assets/app.js || { echo VC219_JS_SEGNEW_MISSING; exit 1; }
grep -Fq 'chatPage","0","50"' $APP/assets/app.js || { echo VC219_JS_PAGE_SIZE_MISSING; exit 1; }
grep -Fq '_cv219Save("assistant",chatBody)' $APP/assets/app.js || { echo VC219_JS_ASSISTANT_SAVE_OUTSIDE_TTS; exit 1; }
if grep -Fq 'if(window._chatAuto)window.chatTtsPlayText(chatBody),chatBody&&bridge("chatSave"' $APP/assets/app.js; then echo VC219_ASSISTANT_SAVE_STILL_UNDER_TTS; exit 1; fi
grep -Fq 'id="btnNewChat"' $APP/assets/index.html || { echo VC219_HTML_NEWCHAT_BTN_MISSING; exit 1; }
grep -Fq 'vc219: 分段卡' $APP/assets/index.html || { echo VC219_HTML_SEGCARD_CSS_MISSING; exit 1; }
grep -Fq 'testVc219();' $APP/java/com/dawoer/npullm/LlamaLogicTest.java || { echo VC219_TEST_MISSING; exit 1; }

# ---- vc216 门禁 ----
grep -Fq 'pageMcp:"pageServices",pageOutbox:"pageServices"' $APP/assets/app.js || { echo VC216_JS_PAGE_PARENT_MISSING; exit 1; }
grep -Fq 'Shizuku 未运行：授权将弹出系统权限窗，你点允许即可。' $APP/assets/app.js || { echo VC216_JS_I18N_DICT_MISSING; exit 1; }
CT_APPLY=$(grep -c 'applyI18nDom()' $APP/assets/app.js || true)
[ "$CT_APPLY" -ge 3 ] || { echo "VC216_JS_I18N_REAPPLY_MISSING=$CT_APPLY"; exit 1; }
if grep -Fq 'st.textContent=n.line' $APP/assets/app.js; then echo VC216_JS_JAVA_LINE_REMAINS; exit 1; fi
if grep -Fq '手机只把「发生了什么」推给 agent' $APP/assets/index.html; then echo VC216_HTML_OUTBOX_HINT_REMAINS; exit 1; fi
grep -Fq '#pageMcp, #pageOutbox { gap: 7px;' $APP/assets/index.html || { echo VC216_CSS_PAGE_GAP_MISSING; exit 1; }
grep -Fq '#pageMcp .card button, #pageOutbox .card button {' $APP/assets/index.html || { echo VC216_CSS_CARD_BTN_MISSING; exit 1; }
grep -Fq 'var TT = (window.T || function (x) { return x; });' $APP/assets/index.html || { echo VC216_HTML_TOOLPANEL_I18N_MISSING; exit 1; }
python3 $ROOT/check-page-structure.py $APP/assets/index.html || { echo VC216_PAGES_NOT_FLAT; exit 1; }

# ---- vc214 门禁 ----
grep -Fq 'id="notifDigestCard"' $APP/assets/index.html || { echo VC214_HTML_DIGEST_CARD_MISSING; exit 1; }
grep -Fq 'data-i18n="通知汇总设置"' $APP/assets/index.html || { echo VC214_HTML_SETTINGS_TITLE_MISSING; exit 1; }
if grep -Fq 'id="notifAutoModel"' $APP/assets/index.html; then echo VC215_HTML_AUTOMODEL_REMAINS; exit 1; fi
grep -Fq '<option value="0" data-i18n="关">关</option>' $APP/assets/index.html || { echo VC214_HTML_PERIOD_OFF_MISSING; exit 1; }
grep -Fq '<option value="10">10</option>' $APP/assets/index.html || { echo VC214_HTML_COUNT_10_MISSING; exit 1; }
grep -Fq 'id="svcOutboxWlRow"' $APP/assets/index.html || { echo VC214_HTML_WLROW_MISSING; exit 1; }
if grep -Fq 'id="notifPipeLast"' $APP/assets/index.html; then echo VC214_HTML_OLD_TEXT_BLOCK_REMAINS; exit 1; fi
grep -Fq 'digestTakeFocus' $APP/assets/app.js || { echo VC214_JS_FOCUS_MISSING; exit 1; }
grep -Fq 'notifDigestText' $APP/assets/app.js || { echo VC214_JS_DIGEST_FILL_MISSING; exit 1; }
grep -Fq 'outboxWlRowSync' $APP/assets/app.js || { echo VC214_JS_WLROW_MISSING; exit 1; }
if grep -Fq 'ensureLocalModel' $APP/java/com/dawoer/npullm/mcp/notif/NotifRunner.java; then echo VC215_JAVA_AUTOSTART_REMAINS; exit 1; fi
if grep -Fq 'ACTION_DIGEST_START' $APP/java/com/dawoer/npullm/ServerService.java; then echo VC215_JAVA_DIGEST_ACTION_REMAINS; exit 1; fi
grep -Fq 'int[] PERIODS = {0,' $APP/java/com/dawoer/npullm/mcp/notif/NotifPipeline.java || { echo VC214_JAVA_PERIOD_OFF_MISSING; exit 1; }
grep -Fq 'int[] COUNTS = {0, 10,' $APP/java/com/dawoer/npullm/mcp/notif/NotifPipeline.java || { echo VC214_JAVA_COUNT_10_MISSING; exit 1; }

# ---- vc215 门禁 ----
grep -Fq 'window._chatToolsPaint=function' $APP/assets/app.js || { echo VC215_JS_TOOLS_PAINT_MISSING; exit 1; }
if grep -Fq 'try{window.chatRestore();' $APP/assets/app.js; then echo VC215_JS_CHAT_RESTORE_REMAINS; exit 1; fi
grep -Fq 'localStorage.removeItem("npullmChatHist")' $APP/assets/app.js || { echo VC215_JS_FRESH_CHAT_MISSING; exit 1; }
grep -Fq 'window.openExt=function' $APP/assets/app.js || { echo VC215_JS_OPENEXT_MISSING; exit 1; }
grep -Fq '#svcAsrKey, #svcMcpKey { flex: 1;' $APP/assets/index.html || { echo VC215_CSS_MCPKEY_ALIGN_MISSING; exit 1; }
grep -Fq 'id="mcpPermCard"' $APP/assets/index.html || { echo VC215_HTML_MCP_PERM_CARD_MISSING; exit 1; }
grep -Fq 'https://www.pocketorca.com' $APP/assets/index.html || { echo VC215_HTML_SITE_LINK_MISSING; exit 1; }
grep -Fq 'https://github.com/PocketOrca/PocketOrca-LLM' $APP/assets/index.html || { echo VC215_HTML_STAR_LINK_MISSING; exit 1; }
grep -Fq '#btnMcpMain, #btnOutboxMain {' $APP/assets/index.html || { echo VC215_CSS_MAIN_BTN_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc215-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC216_PROTO_TAG_REGRESSED; exit 1; fi
if grep -Fq 'PROTO_TAG = "vc216-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC217_PROTO_TAG_REGRESSED; exit 1; fi

# ---- vc198 门禁：严格模式全局注入 + 按钮幂等（vc197 事故的护栏）----
# app.js 首行是 "use strict"：注入的全局必须挂 window.，裸赋值/裸读都会 ReferenceError
# 并中断整个 script（vc197 实测：服务页所有按钮失效、MCP 开关点不动）。
grep -q 'window\._chatToolsPack' "$APP/assets/app.js" || { echo VC198_GATE_CHATTOOLSPACK_NOT_WINDOW; exit 1; }
if grep -qE '(^|[^.A-Za-z0-9_])_chatToolsPack=function' "$APP/assets/app.js"; then echo VC198_GATE_BARE_ASSIGN; exit 1; fi
if grep -qE '(^|[^.A-Za-z0-9_&_])_chatToolsPack\(' "$APP/assets/app.js"; then echo VC198_GATE_BARE_CALL; exit 1; fi
BTN_N=$(grep -c 'id="btnChatTools"' "$APP/assets/index.html" || true)
[ "$BTN_N" = "1" ] || { echo "VC198_GATE_BTN_COUNT=$BTN_N"; exit 1; }
grep -Fq 'if(cfg)cfg.textContent=p.join(" · ")' $APP/assets/app.js || { echo VC188_JS_OUTBOX_DETAIL_MISSING; exit 1; }
grep -Fq 'st.textContent=T("运行中 · 待投 ")' $APP/assets/app.js || { echo VC190_JS_OUTBOX_STATS_ROW_MISSING; exit 1; }
if grep -Fq 'dst.textContent=(src&&src.textContent)' $APP/assets/app.js; then echo VC188_JS_OLD_MIRROR_REMAINS; exit 1; fi
# ---- vc199: chat 工具档真正生效（三断点护栏）----
# 1) JS 必须把 tools 注入到 **对象** 再序列化（挂在 JSON 字符串上会被严格模式静默吞掉）
grep -Fq '_bo.tools=_tl' $APP/assets/app.js || { echo VC199_JS_TOOLS_OBJECT_INJECT_MISSING; exit 1; }
if grep -Fq 'd.tools=JSON.parse(bridge("chatToolsList")' $APP/assets/app.js; then echo VC199_JS_STRING_TOOLS_REMAINS; exit 1; fi
# 2) 调用点必须把返回值赋回 d（逗号表达式丢弃返回值 = tools 白拼）
grep -Fq 'd=window._chatToolsPack?window._chatToolsPack(d):d' $APP/assets/app.js || { echo VC199_JS_PACK_RETURN_DROPPED; exit 1; }
# 3) 工具调用行要有前端渲染函数（Java 侧只 evalJs，缺了就是静默无显示）
grep -Fq 'window.onChatTool=function' $APP/assets/app.js || { echo VC199_JS_ONCHATTOOL_MISSING; exit 1; }
# 4) Java: tools/list 必须包成 OpenAI function schema
grep -Fq 'wrap.put("type", "function");' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC199_JAVA_TOOLSWRAP_MISSING; exit 1; }
grep -Fq 'fn.put("parameters", schema);' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC199_JAVA_PARAMS_MISSING; exit 1; }
# 5) Java: 无 --jinja 时 llama-server 直接拒 tools 请求（上游 server-common.cpp 原文：
#    "tools param requires --jinja flag"）
grep -Fq 'cmd.add("--jinja")' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC199_JAVA_JINJA_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc198-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC199_PROTO_TAG_STALE; exit 1; fi
# ---- vc200: 工具 schema 合法性（非法 schema 会让 llama-server 建 grammar 时 500，整份工具表全废）----
# 反向门禁：properties 的值必须是 schema 对象，不许把数组塞进 properties
if grep -Fq 'props.put("enum", en);' $APP/java/com/dawoer/npullm/mcp/tools/ToolSemanticSettings.java; then echo VC200_ENUM_IN_PROPERTIES; exit 1; fi
grep -Fq 'sizeSchema.put("enum", en);' $APP/java/com/dawoer/npullm/mcp/tools/ToolSemanticSettings.java || { echo VC200_ENUM_NOT_ON_SIZE; exit 1; }
grep -Fq 'static boolean validToolSchema(JSONObject schema)' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC200_SCHEMA_GUARD_MISSING; exit 1; }
grep -Fq 'skip invalid schema: ' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC200_GUARD_SKIP_LOG_MISSING; exit 1; }
grep -Fq 'chatAgent", "HTTP "' $APP/java/com/dawoer/npullm/ChatAgentLoop.java || { echo VC200_ERROR_BODY_LOG_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc199-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC200_PROTO_TAG_STALE; exit 1; fi
# ---- vc201: 工具档可诊断（空表/工具缺失必须能看见，不许静默降级）----
grep -Fq 'static final String[] CHAT_TOOLS_WANT' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC201_WANT_CONST_MISSING; exit 1; }
grep -Fq 'String chatToolsInfoJson()' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC201_INFO_MISSING; exit 1; }
grep -Fq 'public String chatToolsInfo()' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC201_BRIDGE_MISSING; exit 1; }
grep -Fq 'chatToolsInfo' $APP/assets/app.js || { echo VC201_JS_PROBE_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc200-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC201_PROTO_TAG_STALE; exit 1; fi
grep -Fq 'id="svcOutboxState" style="margin-top:0; flex:1; min-width:0"' $APP/assets/index.html || { echo VC188_HTML_OUTBOX_ADDR_ROW_MISSING; exit 1; }
if grep -Fq 'copyOutboxEp()' $APP/assets/index.html; then echo VC215_HTML_OUTBOX_COPY_BTN_REMAINS; exit 1; fi
if grep -Fq 'margin-left:6px">outbox</span>' $APP/assets/index.html; then echo VC188_HTML_OUTBOX_TAG_REMAINS; exit 1; fi
# vc189: outbox 唤醒 Key（HTML 输入格 + JS 保存 + Java 状态指纹）
grep -Fq 'id="svcOutboxKey"' $APP/assets/index.html || { echo VC189_HTML_OUTBOX_KEY_MISSING; exit 1; }
grep -Fq 'window.outboxSaveKey' $APP/assets/app.js || { echo VC189_JS_OUTBOX_SAVEKEY_MISSING; exit 1; }
grep -Fq 'o.key_on' $APP/assets/app.js || { echo VC189_JS_OUTBOX_KEYSTATE_MISSING; exit 1; }
grep -Fq 'o.put("key_on", keyOn);' $APP/java/com/dawoer/npullm/mcp/outbox/OutboxWorker.java || { echo VC189_JAVA_OUTBOX_KEY_STATUS_MISSING; exit 1; }
# vc189: 每小时预算必须按「唤醒」计数（一批多事件只算一次），不能按事件数
grep -Fq 'OutboxStore.addWake(appCtx, now);' $APP/java/com/dawoer/npullm/mcp/outbox/OutboxWorker.java || { echo VC189_WAKE_BUDGET_MISSING; exit 1; }
grep -Fq 'OutboxStore.wakeStamps(appCtx, now), now, maxWake' $APP/java/com/dawoer/npullm/mcp/outbox/OutboxWorker.java || { echo VC189_WAKE_BUDGET_USED_MISSING; exit 1; }

# ---- vc190: audio_set_volume + MCP key 重置 + 推送卡统计 ----
grep -Fq 'reg.register(ToolAudio.def(this));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC190_TOOL_AUDIO_MISSING; exit 1; }
grep -Fq 'public static int streamId(String name)' $APP/java/com/dawoer/npullm/mcp/audio/McpAudioLogic.java || { echo VC190_AUDIO_LOGIC_MISSING; exit 1; }
grep -Fq 'mcp/audio/*.java' $0 || { echo VC190_SRCSET_AUDIO_MISSING; exit 1; }
grep -Fq 'android.permission.MODIFY_AUDIO_SETTINGS' $APP/AndroidManifest.xml || { echo VC190_MANIFEST_AUDIO_PERM_MISSING; exit 1; }
grep -Fq 'public String mcpKeyReset()' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC190_KEY_RESET_BRIDGE_MISSING; exit 1; }
grep -Fq 'window._mcpKeyResetT' $APP/assets/app.js || { echo VC190_JS_KEY_RESET_MISSING; exit 1; }
grep -Fq 'McpConfig.resetKey' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC190_KEY_RESET_CALL_MISSING; exit 1; }
grep -Fq '"运行中 · 待投 "' $APP/assets/app.js || { echo VC190_JS_OUTBOX_STATS_MISSING; exit 1; }
grep -Fq 'window.copyOutboxEp' $APP/assets/app.js || { echo VC190_JS_COPY_EP_MISSING; exit 1; }
grep -Fq 'onclick="mcpKeyReset()"' $APP/assets/index.html || { echo VC190_HTML_KEY_RESET_BTN_MISSING; exit 1; }

# ---- vc191: 文本输入 + 剪贴板写 + 单帧截图（chat 演示前把「能点不能填」补掉）----
grep -Fq 'reg.register(ToolClipboard.def(this));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC191_TOOL_CLIPBOARD_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defType(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC191_TOOL_TYPE_MISSING; exit 1; }
grep -Fq 'reg.register(ToolScreen.def(this));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC191_TOOL_SCREEN_MISSING; exit 1; }
grep -Fq 'public static boolean isAscii(String s)' $APP/java/com/dawoer/npullm/mcp/ui/McpTypeLogic.java || { echo VC191_TYPE_LOGIC_MISSING; exit 1; }
grep -Fq 'public static int[] scaleFor(int w, int h, int maxW)' $APP/java/com/dawoer/npullm/mcp/ui/McpScreenLogic.java || { echo VC191_SCREEN_LOGIC_MISSING; exit 1; }
grep -Fq 'static String precheck(Context ctx)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC191_PRECHECK_NOT_SHARED; exit 1; }
grep -Fq 'public static McpResult imageWithMeta' $APP/java/com/dawoer/npullm/mcp/McpResult.java || { echo VC191_IMAGE_META_MISSING; exit 1; }
grep -Fq '"keyevent", "279"' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC191_PASTE_KEY_MISSING; exit 1; }
# 反向门禁：剪贴板只写不读（后台读恒空，做了就是谎报）
if grep -Fq 'getPrimaryClip' $APP/java/com/dawoer/npullm/mcp/tools/ToolClipboard.java; then echo VC191_CLIPBOARD_READ_SHOULD_BE_ABSENT; exit 1; fi

# ---- vc192: MCP 二级页工具测试台（真接口自调用，不做进程内直调）----
grep -Fq 'public String mcpTools()' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC192_BRIDGE_TOOLS_MISSING; exit 1; }
grep -Fq 'public String mcpCall(final String name, final String argsJson)' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC192_BRIDGE_CALL_MISSING; exit 1; }
grep -Fq 'public static String call(Context ctx, String name, String argsJson)' $APP/java/com/dawoer/npullm/mcp/McpSelfClient.java || { echo VC192_SELFCLIENT_MISSING; exit 1; }
grep -Fq '127.0.0.1' $APP/java/com/dawoer/npullm/mcp/McpSelfClient.java || { echo VC192_NOT_LOCAL_ENDPOINT; exit 1; }
# 反向门禁：桥必须走 HTTP，不得直接拿 registry 调（否则面板绿而外部不通）
if grep -Fq 'McpToolRegistry' $APP/java/com/dawoer/npullm/mcp/McpSelfClient.java; then echo VC192_SELFCLIENT_BYPASSES_HTTP; exit 1; fi
grep -Fq 'id="mcpToolCard"' $APP/assets/index.html || { echo VC192_HTML_CARD_MISSING; exit 1; }
grep -Fq 'window.mcpToolRefresh = function' $APP/assets/index.html || { echo VC192_HTML_REFRESH_MISSING; exit 1; }
grep -Fq 'window.mcpToolRunPreset = function' $APP/assets/index.html || { echo VC192_HTML_PRESET_MISSING; exit 1; }
grep -Fq 'data:" + (item.mimeType' $APP/assets/index.html || { echo VC192_HTML_IMAGE_RENDER_MISSING; exit 1; }
grep -Fq 'mcpCall' $APP/assets/index.html || { echo VC192_HTML_BRIDGE_CALL_MISSING; exit 1; }

# ---- vc193: 坐标三件套（自绘 UI 唯一可操作路径）+ 熔断护栏 ----
grep -Fq 'public static McpToolDef defTapXy' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_DEF_TAPXY_MISSING; exit 1; }
grep -Fq 'public static McpToolDef defSwipeXy' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_DEF_SWIPEXY_MISSING; exit 1; }
grep -Fq 'public static McpToolDef defBack' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_DEF_BACK_MISSING; exit 1; }
grep -Fq '"ui_tap_xy"' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_NAME_TAPXY_MISSING; exit 1; }
grep -Fq '"ui_swipe_xy"' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_NAME_SWIPEXY_MISSING; exit 1; }
grep -Fq '"ui_back"' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_NAME_BACK_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defTapXy(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC193_REG_TAPXY_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defSwipeXy(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC193_REG_SWIPEXY_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defBack(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC193_REG_BACK_MISSING; exit 1; }
grep -Fq 'markChange' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_BREAKER_MISSING; exit 1; }
grep -Fq 'BIN_INPUT, "keyevent", "4"' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_BACK_KEYEVENT_MISSING; exit 1; }
grep -Fq '坐标越界' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_BOUNDS_CHECK_MISSING; exit 1; }
# 护栏不可退：坐标工具必须挂在 UiGate（Shizuku + scope ui_control）上，且黑名单/预检不能漏
UI_GATE_N=$(grep -c 'new UiGate(ctx)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || true)
[ "$UI_GATE_N" -ge 7 ] || { echo VC193_UIGATE_COUNT_BAD; exit 1; }
grep -Fq 'McpUiLogic.blockedPkg(cur)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC193_BLACKLIST_MISSING; exit 1; }

# ---- vc194: 屏幕尺寸三级兜底 + 自绘界面的像素证据 + proto 串跟版本 ----
grep -Fq 'ShellClient.run(ctx, BIN_WM, "size")' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC194_WM_ARGV_MISSING; exit 1; }
if grep -Fq 'wm size 2>/dev/null | grep' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java; then echo VC194_OLD_WM_PIPE_STILL_THERE; exit 1; fi
grep -Fq 'static int[] displaySize(Context ctx)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC194_DISPLAY_FALLBACK_MISSING; exit 1; }
grep -Fq 'int[] ov = sizeAfter(out, "Override size:")' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC194_OVERRIDE_FIRST_MISSING; exit 1; }
grep -Fq 'static String prePixelSig(Context ctx)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC194_PIXEL_PRESIG_MISSING; exit 1; }
grep -Fq 'static Boolean pixelChanged(Context ctx, String pre)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC194_PIXEL_CHANGED_MISSING; exit 1; }
grep -Fq 'public static String screenSig(Context ctx)' $APP/java/com/dawoer/npullm/mcp/tools/ToolScreen.java || { echo VC194_SCREENSIG_MISSING; exit 1; }
grep -Fq 'public static String pixelSig(int w, int h, int[] argb, int topSkip)' $APP/java/com/dawoer/npullm/mcp/ui/McpScreenLogic.java || { echo VC194_PIXELSIG_MISSING; exit 1; }
# vc194b: 像素基线不许再按节点数猜（真机反例：SMZDM 11 节点仍是自绘 UI）
if grep -Fq 's.nodes.size() >= SELF_DRAWN_NODE_LIMIT' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java; then echo VC194B_PIXEL_GATED_BY_NODE_COUNT; exit 1; fi
PIXEL_CHANGE_N=$(grep -c 'pixelChanged(ctx, preSig)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || true)
[ "$PIXEL_CHANGE_N" -ge 4 ] || { echo VC194_PIXEL_EVIDENCE_NOT_WIRED; exit 1; }

# ---- vc195: 弹层窗口提示（window_note）+ 坐标合法域以屏幕为准 ----
grep -Fq 'static String windowGap(int w, int h, Context ctx)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC195_WINDOWGAP_MISSING; exit 1; }
WINDOW_NOTE_N=$(grep -c 'o.put("window_note", windowNote)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || true)
[ "$WINDOW_NOTE_N" -ge 2 ] || { echo VC195_WINDOW_NOTE_NOT_WIRED; exit 1; }
grep -Fq 'static int[] boundsFor(int[] screen, int[] win)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC195_BOUNDSFOR_MISSING; exit 1; }
grep -Fq 'Math.max(screen[0], win[0])' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC195_BOUND_NOT_SCREEN_BASED; exit 1; }
grep -Fq 'static String popupNote(int[] win, int[] screen)' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC195_POPUPNOTE_MISSING; exit 1; }
grep -Fq 'lastWindowNote != null' $APP/java/com/dawoer/npullm/mcp/tools/ToolUi.java || { echo VC195_TAPXY_POPUP_HINT_MISSING; exit 1; }

# vc196: MCP 工具名/scope 键一律下划线式。点号在 MCP 规范里合法，但 OpenAI/Anthropic
# 的 function name 正则是 ^[a-zA-Z0-9_-]{1,64}$，任何不做转换的客户端转发即 400。
DOT_N=$(grep -rcE '"(apps|audio|calllog|clipboard|contacts|device|events|messages|notifications|screen|settings|sms|tts|ui)\.(launch|now|set_volume|list|write|state|diagnose|poll|send|capture|get|set|speak|dump|tap|tap_xy|swipe|swipe_xy|back|type|control)"' $APP/java/com/dawoer/npullm/ | awk -F: '{s+=$2} END{print s+0}' || true)
[ "$DOT_N" -eq 0 ] || { echo VC196_DOT_NAME_REMAINS_$DOT_N; exit 1; }
UND_N=$(grep -rcE '"(ui|device|settings|sms|screen|clipboard|messages|tts|audio|apps|foreground|calllog|contacts|notifications|events)_(dump|tap|tap_xy|swipe|swipe_xy|back|type|control|state|diagnose|get|set|list|capture|write|send|speak|set_volume|launch|now)"' $APP/java/com/dawoer/npullm/mcp | awk -F: '{s+=$2} END{print s+0}' || true)
[ "$UND_N" -ge 20 ] || { echo VC196_UNDERSCORE_NAMES_MISSING_$UND_N; exit 1; }
grep -Fq 'window.mcpMainToggle' $APP/assets/app.js || { echo VC187_JS_MCP_MAIN_MISSING; exit 1; }
grep -Fq 'window.outboxMainToggle' $APP/assets/app.js || { echo VC187_JS_OUTBOX_MAIN_MISSING; exit 1; }
grep -Fq 'id="pageMcp"' $APP/assets/index.html || { echo VC187_HTML_MCP_PAGE_MISSING; exit 1; }
grep -Fq 'id="pageOutbox"' $APP/assets/index.html || { echo VC187_HTML_OUTBOX_PAGE_MISSING; exit 1; }
grep -Fq 'if(ragOn&&r&&r.key_on)' $APP/assets/app.js || { echo VC180_RAG_KEY_GATE_MISSING; exit 1; }
grep -Fq '_spkr&&(_spRun&&_sp&&_sp.key_fp?(' $APP/assets/app.js || { echo VC180_TTS_KEY_GATE_MISSING; exit 1; }
grep -Fq '_sakr&&(_saRun&&_sa&&_sa.key_fp?(' $APP/assets/app.js || { echo VC180_ASR_KEY_GATE_MISSING; exit 1; }
grep -Fq '#svcInfKey, #svcRagKey, #svcSpeechKey, #svcAsrKey, #svcMcpKey { flex: 1' $APP/assets/index.html || { echo VC180_KEY_ALIGN_CSS_MISSING; exit 1; }

# ---- vc184 (S4 GUI)：三工具 + scope + 源集 ----
grep -Fq 'public static final String UI = "ui_control";' $APP/java/com/dawoer/npullm/mcp/McpScope.java || { echo VC184_SCOPE_UI_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defDump(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC184_UI_DUMP_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defTap(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC184_UI_TAP_MISSING; exit 1; }
grep -Fq 'reg.register(ToolUi.defSwipe(this, trace));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC184_UI_SWIPE_MISSING; exit 1; }
grep -Fq 'mcp/ui/*.java' $0 || { echo VC184_SRCSET_UI_MISSING; exit 1; }
grep -Fq 'svcUiScopeToggle' $APP/assets/app.js || { echo VC184_JS_UI_TOGGLE_MISSING; exit 1; }

# ---- vc185 (S5 outbox)：事件表 + 采集入队 + 投递 worker + events_poll/tts_speak ----
grep -Fq 'reg.register(ToolEvents.def(this));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC185_TOOL_EVENTS_MISSING; exit 1; }
grep -Fq 'reg.register(ToolTts.def(this));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC185_TOOL_TTS_MISSING; exit 1; }
grep -Fq 'OutboxIngest.offer(this, "notification"' $APP/java/com/dawoer/npullm/mcp/access/NotificationCollector.java || { echo VC185_INGEST_HOOK_MISSING; exit 1; }
grep -Fq 'OutboxForegroundService' $APP/AndroidManifest.xml || { echo VC185B_SVC_MISSING; exit 1; }
grep -Fq 'mcpOutboxService' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC185B_BRIDGE_MISSING; exit 1; }
grep -Fq 'id="svcOutboxCard"' $APP/assets/index.html || { echo VC185B_CARD_MISSING; exit 1; }
! grep -Fq 'OutboxWorker.start(this);' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC185B_MCP_STILL_OWNS_WORKER; exit 1; }
grep -Fq 'mcp/outbox/*.java' $0 || { echo VC185B_SRCSET_MISSING; exit 1; }
grep -Fq 'mcp/outbox/*.java' $0 || { echo VC185_OUTBOX_SRCSET_MISSING; exit 1; }
grep -Fq 'id="svcOutboxOn"' $APP/assets/index.html || { echo VC185_HTML_OUTBOX_MISSING; exit 1; }
grep -Fq 'id="svcOutboxEp"' $APP/assets/index.html || { echo VC185_HTML_ENDPOINT_MISSING; exit 1; }
grep -Fq 'mcpOutboxStatus' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC185_BRIDGE_STATUS_MISSING; exit 1; }
grep -Fq 'mcpOutboxSet' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC185_BRIDGE_SET_MISSING; exit 1; }
grep -Fq 'id="svcMcpScopeUi"' $APP/assets/index.html || { echo VC184_HTML_UI_SCOPE_MISSING; exit 1; }

# ---- vc186 (诊断)：device_diagnose 工具 + trace 落盘 + GET /diagnose ----
grep -Fq 'reg.register(ToolDiag.def(this, reg));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC186_TOOL_DIAG_MISSING; exit 1; }
grep -Fq 'core.setDiagSource(new DiagSnap(this, reg));' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC186_DIAG_SOURCE_MISSING; exit 1; }
grep -Fq 'McpTraceFile traceFile = new McpTraceFile(' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC186_TRACE_FILE_MISSING; exit 1; }
grep -Fq '"/diagnose".equals(p)' $APP/java/com/dawoer/npullm/mcp/McpServer.java || { echo VC186_DIAG_ENDPOINT_MISSING; exit 1; }
# vc194: proto 串必须跟当前 VC —— 旧门禁钉死字面量 vc186-mcp3，等于每次 bump 都被它按着不动
grep -Fq "PROTO_TAG = \"vc$VC-" $APP/java/com/dawoer/npullm/mcp/McpServer.java || { echo VC194_PROTO_TAG_STALE; exit 1; }
grep -Fq 'trace.tool(name, a, r != null && !r.isError' $APP/java/com/dawoer/npullm/mcp/McpToolRegistry.java || { echo VC186_TRACE_IN_REGISTRY_MISSING; exit 1; }
grep -Fq 'mcp/diag/*.java' $0 || { echo VC186_SRCSET_DIAG_MISSING; exit 1; }
grep -Fq 'session.getQueryParameterString()' $APP/java/com/dawoer/npullm/mcp/transport/McpHttpServer.java || { echo VC186_QUERY_DROPPED; exit 1; }
grep -q 'function pageBack(' $APP/assets/app.js || { echo VC179_JS_PAGEBACK_MISSING; exit 1; }
grep -q 'window.pageBack=pageBack' $APP/assets/app.js || { echo VC179_JS_PAGEBACK_EXPORT_MISSING; exit 1; }
grep -q 'function pillSync(' $APP/assets/app.js || { echo VC179_JS_PILLSYNC_MISSING; exit 1; }
grep -q 'function kvPick(' $APP/assets/app.js || { echo VC179_JS_KVPICK_MISSING; exit 1; }
grep -q 'function kvUlSync(' $APP/assets/app.js || { echo VC179_JS_KVULSYNC_MISSING; exit 1; }
# 1102 用户裁决：二级页不放返回箭头（改用系统返回键/侧滑），KV 钳制静默不加提示语
grep -q 'class="subback"' $APP/assets/index.html && { echo VC179_HTML_BACK_SHOULD_BE_GONE; exit 1; }
grep -q 'id="kvPhint"' $APP/assets/index.html && { echo VC179_HTML_KVHINT_SHOULD_BE_GONE; exit 1; }
grep -q 'classList.toggle("stop",!!r.alive)' $APP/assets/app.js || { echo VC178_JS_STOP_CLASS_MISSING; exit 1; }
grep -Fq '#pageSpeech .btn-row, #pageAsr .btn-row' $APP/assets/index.html || { echo VC178_HTML_BTNROW_CSS_MISSING; exit 1; }
grep -Fq '#pageAsr .card .btn-row > #btnAsrRec' $APP/assets/index.html || { echo VC178_HTML_RECBTN_CSS_MISSING; exit 1; }
grep -Fq '#pageSpeech .card .btn-row.inline > button' $APP/assets/index.html || { echo VC178_HTML_INLINE_ROW_CSS_MISSING; exit 1; }
node --check $APP/assets/app.js || { echo APP_JS_TRANSFORM_FAILED; exit 1; }
grep -q "_bmoeOn" $APP/assets/app.js || { echo BMOE_VAR_LOST_IN_CHAIN; exit 1; }
npx --yes terser $APP/assets/app.js -o $APP/assets/app.js.min -c -m --comments false
mv $APP/assets/app.js.min $APP/assets/app.js
# inject version into minified JS APP_VER (generic: replaces placeholder OR any previous version)
# 用户要求(0924)：UI 版本只显示 1.4.0，不再带 build 号。分隔符用 #（版本号含 . 会撞 | / |）
sed -i -E "s#APP_VER=\"[^\"]*\"#APP_VER=\"$VN\"#" $APP/assets/app.js
grep -q "APP_VER=\"$VN\"" $APP/assets/app.js || { echo APPVER_INJECT_FAILED; exit 1; }
# vc137: _bmoeOn is NOT forced at build time any more — it now restores the user's
# "启用MOE服务" switch (localStorage npullmMoeSvc, default off).  The old sed here
# rewrote the initializer to true and would silently re-enable MoE detection.
# The bmoe runtime closure still ships in both variants (BMOE_FLAG above), so the
# switch needs no rebuild to work.
grep -q '_bmoeOn="moe"===_engineBk' $APP/assets/app.js || { echo BMOE_DEFAULT_OFF_LOST; exit 1; }
grep -q "_bmoeOn=true;" $APP/assets/app.js && { echo BMOE_FORCED_ON_REMAINS; exit 1; }

# ================= vc207：通知归档数据层门禁（DESIGN-vc207 §2 §3）=================
NC=$APP/java/com/dawoer/npullm/mcp/access/NotificationCollector.java
NL=$APP/java/com/dawoer/npullm/mcp/notif/McpNotifLogic.java
OS=$APP/java/com/dawoer/npullm/mcp/outbox/OutboxStore.java
TA=$APP/java/com/dawoer/npullm/mcp/tools/ToolNotifArchive.java
[ -f "$NL" ] || { echo VC207_LOGIC_FILE_MISSING; exit 1; }
grep -Fq "onNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap)" $NC || { echo VC207_TWO_ARG_OVERRIDE_MISSING; exit 1; }
grep -Fq "McpNotifLogic.dropReason" $NC || { echo VC207_EXPLICIT_GATE_NOT_WIRED; exit 1; }
grep -Fq "EXTRA_MESSAGES" $NC || { echo VC207_MESSAGES_EXTRA_MISSING; exit 1; }
grep -Fq "EXTRA_CONVERSATION_TITLE" $NC || { echo VC207_CONV_TITLE_MISSING; exit 1; }
grep -Fq "CREATE TABLE IF NOT EXISTS notif" $OS || { echo VC207_NOTIF_TABLE_MISSING; exit 1; }
grep -Fq "CONFLICT_IGNORE" $OS || { echo VC207_DEDUPE_INSERT_MISSING; exit 1; }
grep -Fq "delete(\"notif\"" $OS || { echo VC207_PRUNE_MISSING; exit 1; }
grep -Fq "notifications_archive_stats" $TA || { echo VC207_STATS_TOOL_MISSING; exit 1; }
grep -Fq "notifications_archive_query" $TA || { echo VC207_QUERY_TOOL_MISSING; exit 1; }
grep -Fq "notifications_archive_export" $TA || { echo VC207_EXPORT_TOOL_MISSING; exit 1; }
# 纯逻辑层必须零 android 依赖（要能在 JVM 直接断言）
if grep -q "^import android" $NL; then echo VC207_LOGIC_ANDROID_DEP; exit 1; fi
grep -Fq "enabledDefaultOn" $APP/java/com/dawoer/npullm/mcp/McpScope.java || { echo VC207_SCOPE_DEFAULT_ON_MISSING; exit 1; }
grep -Fq "archiveTotalCached" $APP/java/com/dawoer/npullm/mcp/McpServer.java || { echo VC207_HEALTH_NOTIF_MISSING; exit 1; }
# 红线：归档工具不得走 RING 快照（那是原文明文的唯一来源）
if grep -Fq "NotificationCollector.snapshot" $TA; then echo VC207_RAW_SNAPSHOT_LEAK; exit 1; fi
grep -Fq "reg.register(ToolNotifArchive.defExport(this));" $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC207_TOOLS_NOT_REGISTERED; exit 1; }

# ================= vc208：通知汇总管道门禁（DESIGN §4 §5）=================
NP=$APP/java/com/dawoer/npullm/mcp/notif/NotifPipeline.java
NR=$APP/java/com/dawoer/npullm/mcp/notif/NotifRunner.java
OSW=$APP/java/com/dawoer/npullm/mcp/outbox/OutboxWorker.java
[ -f "$NP" ] || { echo VC208_PIPELINE_FILE_MISSING; exit 1; }
[ -f "$NR" ] || { echo VC208_RUNNER_FILE_MISSING; exit 1; }
if grep -q "^import android" "$NP"; then echo VC208_PIPELINE_ANDROID_DEP; exit 1; fi
grep -Fq "public static JSONObject decide(" "$NP" || { echo VC208_DECIDE_MISSING; exit 1; }
grep -Fq "SEG_ROWS = 60" "$NP" || { echo VC208_MAPREDUCE_SEG_MISSING; exit 1; }
grep -Fq "redactRowsForAgent" "$NP" || { echo VC208_PRIVACY_FILTER_MISSING; exit 1; }
grep -Fq "notif_digest" "$NR" || { echo VC208_CHANNEL_MISSING; exit 1; }
grep -Fq "LocalKeyAccess.localServiceKey" "$NR" || { echo VC208_LOCAL_KEY_MISSING; exit 1; }
grep -Fq "Idempotency-Key" "$NR" || { echo VC208_IDEM_HEADER_MISSING; exit 1; }
grep -Fq "markNotifConsumed" "$NR" || { echo VC208_CONSUME_MISSING; exit 1; }
grep -Fq "NotifRunner.onEntriesAdded" "$NC" || { echo VC208_COUNT_TRIGGER_NOT_WIRED; exit 1; }
grep -Fq "NotifRunner.tick" "$OSW" || { echo VC208_WORKER_TICK_MISSING; exit 1; }
grep -Fq "countNotifUnconsumed" $APP/java/com/dawoer/npullm/mcp/outbox/OutboxStore.java || { echo VC208_UNCONSUMED_QUERY_MISSING; exit 1; }
grep -Fq 'id="notifPipeCard"' $APP/assets/index.html || { echo VC208_HTML_CARD_MISSING; exit 1; }
grep -Fq 'id="notifPipeMode"' $APP/assets/index.html || { echo VC208_HTML_MODE_MISSING; exit 1; }
grep -Fq 'id="btnNotifPush"' $APP/assets/index.html || { echo VC208_HTML_PUSH_MISSING; exit 1; }
grep -Fq 'window.notifPipePush=function' $APP/assets/app.js || { echo VC208_JS_PUSH_MISSING; exit 1; }
grep -Fq 'window.notifPipeSet=function' $APP/assets/app.js || { echo VC208_JS_SET_MISSING; exit 1; }
grep -Fq 'notifPipeStatus' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC208_BRIDGE_STATUS_MISSING; exit 1; }
grep -Fq 'notifPipePush' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC208_BRIDGE_PUSH_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc207-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC208_PROTO_TAG_STALE; exit 1; fi

# ================= vc210：libc++ 能力门（S23U 遮蔽回归修复）=================
# 事故：vc118 无条件把 stub/libc++.so 指向 /system/lib64，在 Android 14/OneUI 上
# 遮蔽了捆绑的全符号 libc++ → 捆绑 libhidlbase.so 的 UND
# _ZTVNSt3__114basic_ifstream... 无解 → dlopen 失败 → libcdsprpc 断链 →
# HTP 注册为空 → --device HTP0 报 invalid device（S23U 真机 logcat 实锤）。
# 修法=建链前按二进制判据（闭包 UND ∩ 捆绑导出 − 系统导出）决定是否遮蔽。
SLS=$APP/java/com/dawoer/npullm/SysLibStubs.java
[ -f "$SLS" ] || { echo VC210_LIBCXX_GATE_MISSING; exit 1; }
grep -Fq "static int ensureGated(" "$SLS" || { echo VC210_LIBCXX_GATE_MISSING; exit 1; }
grep -Fq "static String shadowBlocker(" "$SLS" || { echo VC210_SHADOW_BLOCKER_MISSING; exit 1; }
grep -Fq "LIBCXX_CONSUMERS" "$SLS" || { echo VC210_CONSUMERS_MISSING; exit 1; }
grep -Fq "static Set<String> dynSyms(" "$SLS" || { echo VC210_DYNSYM_MISSING; exit 1; }
# 纯逻辑层必须零 android 依赖（要能在 JVM 直接断言）
if grep -q "^import android" "$SLS"; then echo VC210_LOGIC_ANDROID_DEP; exit 1; fi
grep -Fq 'SysLibStubs.ensureGated(stubDir, "libc++.so"' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC210_HTP_GATE_MISSING; exit 1; }
if grep -Fq 'SysLibStubs.ensure(stubDir, new String[]{"libc++.so"}' $APP/java/com/dawoer/npullm/LlamaServerManager.java; then echo VC210_HTP_UNGATED_SHADOW; exit 1; fi
grep -Fq 'SysLibStubs.ensureGated(sysStub, "libc++.so"' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC210_BMOE_GATE_MISSING; exit 1; }
grep -Fq 'SysLibStubs.ensure(sysStub, new String[]{"libdmabufheap.so"}' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC210_DMABUFHEAP_UNCHANGED; exit 1; }
if grep -Fq 'PROTO_TAG = "vc209-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC210_PROTO_TAG_STALE; exit 1; fi

# ======== vc211：DSP vendor 库源选择（S23U err 114/0x72 = AEE_ECONNREFUSED）========
# 捆绑 libcdsprpc 取自 A16 机型，在 A14/OneUI 上连 DSPRPC_GET_DSP_INFO 都被拒
# （114=0x72=ECONNREFUSED）。修法=设备 /vendor/lib64 版可读且 dynsym 覆盖全部
# dlsym(required) 符号时整套前置，否则维持捆绑；逃逸阀 vendor_src=apk。
VD=$APP/java/com/dawoer/npullm/VendorDsp.java
[ -f "$VD" ] || { echo VC211_VENDOR_SRC_MISSING; exit 1; }
grep -Fq "static File prepare(" "$VD" || { echo VC211_VENDOR_SRC_MISSING; exit 1; }
grep -Fq "REQ_SYMS" "$VD" || { echo VC211_REQSYMS_MISSING; exit 1; }
grep -Fq "AEE_ECONNREFUSED" "$VD" || { echo VC211_ROOTCAUSE_DOC_MISSING; exit 1; }
if grep -q "^import android" "$VD"; then echo VC211_VENDOR_ANDROID_DEP; exit 1; fi
grep -Fq "VendorDsp.prepare(" $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC211_LSM_NOT_WIRED; exit 1; }
grep -Fq "forceBundledVendor()" $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC211_ESCAPE_VALVE_MISSING; exit 1; }

# ======== vc212：DSP vendor 闭包按 ELF DT_NEEDED 传递补齐 ========
# vc211 只前置固定白名单，S23U 设备版 libcdsprpc 还需要 HIDL 版 dsp 库，
# linker 在 dlopen 阶段就拒绝 → HTP 设备表为空 → --device HTP0 invalid device。
grep -Fq "static int closeDeps(" "$VD" || { echo VC212_CLOSURE_MISSING; exit 1; }
grep -Fq "static List<String> needed(" "$VD" || { echo VC212_NEEDED_MISSING; exit 1; }
grep -Fq "closeDeps(outDir, nativeDir, sysDirs, log" "$VD" || { echo VC212_CLOSURE_NOT_WIRED; exit 1; }
grep -Fq "vendor.qti.hardware.dsp@1.0.so" "$VD" || { echo VC212_ROOTCAUSE_DOC_MISSING; exit 1; }
grep -Fq "testVc212();" $APP/java/com/dawoer/npullm/LlamaLogicTest.java || { echo VC212_TEST_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc211-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC212_PROTO_TAG_STALE; exit 1; fi

# ======== vc213：MCP key 重置可用 / tts_speak 跨进程读 key / 移除 messages_send ========
# 三处缺陷同批：①Bridge.mcpKeyReset 漏 @JavascriptInterface → JS 侧是 undefined（按钮点了没反应）
# ②:mcp 是独立进程，从不 init SpeechConfig → gateKey 恒空 → tts_speak 永远「语音服务尚未初始化」
# ③用户定案下线发短信工具（不可逆 + 被用于套现风险），只留读短信。
grep -A1 -F '@JavascriptInterface' $APP/java/com/dawoer/npullm/MainActivity.java \
  | grep -Fq 'public String mcpKeyReset()' || { echo VC213_BRIDGE_ANNOTATION_MISSING; exit 1; }
grep -Fq 'while (a.tcpProbe(8086, 150)' $APP/java/com/dawoer/npullm/MainActivity.java || { echo VC213_RESET_WAIT_MISSING; exit 1; }
grep -Fq 'SpeechConfig.init(getApplicationContext())' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC213_SPEECH_INIT_MISSING; exit 1; }
grep -Fq 'gate_key_' $APP/java/com/dawoer/npullm/speech/SpeechConfig.java || { echo VC213_GATEKEY_FILE_MISSING; exit 1; }
if grep -Fq 'ToolMessageSend' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java; then echo VC213_SEND_TOOL_RETIRED; exit 1; fi
if [ -f $APP/java/com/dawoer/npullm/mcp/tools/ToolMessageSend.java ]; then echo VC213_SEND_TOOL_FILE_REMAINS; exit 1; fi
grep -Fq 'getPackageInfo(getPackageName(), 0).versionName' $APP/java/com/dawoer/npullm/mcp/transport/McpForegroundService.java || { echo VC213_INFO_VERSION_MISSING; exit 1; }
grep -Fq 'testVc213();' $APP/java/com/dawoer/npullm/LlamaLogicTest.java || { echo VC213_TEST_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc212-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC213_PROTO_TAG_STALE; exit 1; fi

# vc221r3 门禁：GPU 档("ocl")是 in-process JNI，applyExecEnvPolicy 的 ProcessBuilder env 不生效。
# COOPK_DP4A=0 必须在 JniServer 静态块里 setenv（且先于 loadLibrary），否则 Q4_K 重新乱码。
grep -Fq 'Os.setenv(ENV_COOPK_DP4A, "0", true)' $APP/java/com/dawoer/npullm/JniServer.java || { echo VC221R3_JNI_ENV_MISSING; exit 1; }
grep -Fq 'System.loadLibrary("lxgg-opencl")' $APP/java/com/dawoer/npullm/JniServer.java || { echo VC221R3_JNI_LOADLIB_MISSING; exit 1; }
# 顺序判据：setenv 行号必须小于 loadLibrary("ggml-opencl") 行号
L_SET=$(grep -n 'Os.setenv(ENV_COOPK_DP4A' $APP/java/com/dawoer/npullm/JniServer.java | head -1 | cut -d: -f1)
L_LD=$(grep -n 'System.loadLibrary("lxgg-opencl")' $APP/java/com/dawoer/npullm/JniServer.java | head -1 | cut -d: -f1)
[ -n "$L_SET" ] && [ -n "$L_LD" ] && [ "$L_SET" -lt "$L_LD" ] || { echo VC221R3_JNI_ENV_ORDER_BAD; exit 1; }

# ======== vc222：系统公共库组同侧归一（一加 Ace6 / A16：vendor 老 libbinder × system libutils 混代）========
# 设备模式闭包把 /vendor/lib64/libbinder.so 复制进 vqti，而该机 /vendor 无 libutils.so，
# 组内 libutils 取自 /system（A16 已无 get_trace_enabled_tags）→ vendor 老版 libbinder 的
# 未定义符号无人提供 → dlopen libcdsprpc.so 失败 → HTP 表空 → --device HTP0 invalid → exit 1。
# 修法：SYS_GROUP 同侧归一（跨侧整组换同侧）+ 捆绑模式闭包候选侧 /system 优先 + 符号降级回滚。
grep -Fq 'static final String[] SYS_GROUP' "$VD" || { echo VC222_SYS_GROUP_MISSING; exit 1; }
grep -Fq '"libbinder.so", "libbinder_ndk.so", "libutils.so", "libcutils.so"' "$VD" || { echo VC222_SYS_GROUP_CONTENT_BAD; exit 1; }
grep -Fq 'String[] depOrder = useDevice ? sysDirs : sysFirstOrder(sysDirs);' "$VD" || { echo VC222_DEPORDER_MISSING; exit 1; }
grep -Fq 'static String[] sysFirstOrder(' "$VD" || { echo VC222_SYSFIRST_MISSING; exit 1; }
grep -Fq 'String swapped = unifySysGroup(outDir, sysDirs, depOrder, log);' "$VD" || { echo VC222_UNIFY_NOT_WIRED; exit 1; }
grep -Fq 'closeDeps(outDir, nativeDir, sysDirs, log, depOrder)' "$VD" || { echo VC222_CLOSEDEPS_ORDER_NOT_WIRED; exit 1; }
grep -Fq 'restoreGroup(outDir, snap)' "$VD" || { echo VC222_ROLLBACK_MISSING; exit 1; }
grep -Fq 'reconcileSyms(outDir, nativeDir, sysDirs, log, depOrder)' "$VD" || { echo VC222_RECONCILE_ORDER_NOT_WIRED; exit 1; }
grep -Fq 'testVc222();' $APP/java/com/dawoer/npullm/LlamaLogicTest.java || { echo VC222_TEST_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc221-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC222_PROTO_TAG_STALE; exit 1; fi

# ======== vc223：系统 ABI 稳定库一律 /system 优先（OnePlus 15 / SM8850 / A16，llama.cpp #27677 同源）========
# vqti 前置 vendor 版 libbinder/libbinder_ndk 后，FastRPC 走 HAL fallback（app 无权开 /dev/fastrpc-cdsp）
# 时的 AIDL 查找 isDeclared=False → 退回 HIDL 也拿不到 IDspService → openSession 失败 → err 114/0x72。
# 上游实证：只前置 DSP 私有库、系统库留给系统，OpenCL+HTP 双后端可用。
grep -Fq 'static boolean isSysGroup(' "$VD" || { echo VC223_ISSYSGROUP_MISSING; exit 1; }
grep -Fq 'if (isSysGroup(name)) {' "$VD" || { echo VC223_SYSGROUP_PRIORITY_MISSING; exit 1; }
grep -Fq 'File sysLib = findInSys(name, sysFirst);' "$VD" || { echo VC223_SYSFIRST_LOOKUP_MISSING; exit 1; }
grep -Fq 'String[] sysFirst = sysFirstOrder(sysDirs);' "$VD" || { echo VC223_SYSFIRST_DECL_MISSING; exit 1; }
grep -Fq 'isSysGroup(name) ? sysFirstOrder(order) : order' "$VD" || { echo VC223_CLOSEDEPS_SYSGROUP_NOT_WIRED; exit 1; }
grep -Fq 'testVc223();' $APP/java/com/dawoer/npullm/LlamaLogicTest.java || { echo VC223_TEST_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc222-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC223_PROTO_TAG_STALE; exit 1; fi

# ======== vc246：GPU 多模态闪退修复（ocl 档视觉塔强制 CPU）========
# mtmd 加载期 mtmd_select_device(use_gpu=true) 选 GPU buft，OpenCL ctx 未初始化
# → get_alignment null deref SIGSEGV（S25 tombstone 12-11）。修法=ocl 档
# --no-mmproj-offload（shipped libllama-common.so 已含该 flag，1214 strings 命中）。
grep -Fq -- '--no-mmproj-offload' $APP/assets/profiles.json || { echo VC246_MMPROJ_FLAG_MISSING; exit 1; }
python3 -c "
import json,sys
d=json.load(open('$APP/assets/profiles.json'))
p=d['profiles']
ocl=p['ocl']['args']
if '--no-mmproj-offload' not in ocl: print('VC246_OCL_FLAG_MISSING'); sys.exit(1)
if '-ngl 99' not in ocl: print('VC246_OCL_NGL_LOST'); sys.exit(1)
for k in ('htp','cpu','mtp','bmoe'):
    if '--no-mmproj-offload' in p[k].get('args',''): print('VC246_FLAG_LEAKED_'+k.upper()); sys.exit(1)
"
grep -Fq '[mmproj] 视觉塔：CPU' $APP/java/com/dawoer/npullm/LlamaServerManager.java || { echo VC246_MMPROJ_LOGLINE_MISSING; exit 1; }
grep -Fq 'testVc246();' $APP/java/com/dawoer/npullm/LlamaLogicTest.java || { echo VC246_TEST_MISSING; exit 1; }
if grep -Fq 'PROTO_TAG = "vc223-mcp4"' $APP/java/com/dawoer/npullm/mcp/McpServer.java; then echo VC246_PROTO_TAG_STALE; exit 1; fi

echo "== javac =="
# vc205: 编译链修复。vc204 的判定证据是 messages_send 回执 chars=149（正文 79 字）——服务端拿到
# 的是 149 个 U+FFFD，即「请求体缺省 charset 按 UTF-8 解」的补丁根本没进包：build.sh 一直把
# $LIB 里的预编译 nanohttpd jar 当编译输入，libs-vendored/src 下的补丁源码只是摆设。
# 现在改为编源码、把 jar 从 javac -cp 与 d8 输入里彻底摘掉（NanoHTTPD 2.3.1 无第三方依赖，
# 只要 JDK 类，直接编可行；jar 里的 META-INF mimetypes 资源 d8 本来就不带走，行为不变）。
NANO_SRC=$(find $LIB/src/nanohttpd -name '*.java' | sort)
[ -n "$NANO_SRC" ] || { echo VC205_NANO_SRC_MISSING; exit 1; }
grep -Fq 'vc205-utf8-fallback-from-src' $LIB/src/nanohttpd/fi/iki/elonen/NanoHTTPD.java || { echo VC205_NANO_PATCH_MARK_MISSING; exit 1; }
grep -Fq 'contains("charset")' $LIB/src/nanohttpd/fi/iki/elonen/NanoHTTPD.java || { echo VC205_NANO_UTF8_PATCH_MISSING; exit 1; }
# 门禁用正则而非字面量，避免 grep 匹配到自己的这一行
grep -Eq 'nanohttpd-[0-9]+\.[0-9]+\.[0-9]+\.jar' "$0" && { echo VC205_NANO_JAR_STILL_LINKED; exit 1; }
# vc162: speech 包上链（sherpa-onnx classes.jar 提供 com.k2fsa.sherpa.onnx.* API 类）
# vc261: LiteRT-LM 上链（vendor-litert/classes.jar 提供 com.google.ai.edge.litertlm.*;
# 运行时依赖 kotlinx-coroutines-core-jvm-1.8.1.jar，与 kotlin-stdlib 1.9.24 兼容）
$JDK/javac --release 11 -encoding UTF-8 -cp $AJ:$LIB/jsoup-1.17.2.jar:$LIB/sherpa-onnx-1.12.15-classes.jar:$LIB/kotlin-stdlib-1.9.24.jar:$LIB/shizuku-api-13.1.0.jar:$LIB/shizuku-provider-13.1.5.jar:$LIB/shizuku-aidl-13.1.5.jar:$ROOT/vendor-litert/classes.jar:$ROOT/vendor-litert/litert-2.4.1-classes.jar:$LIB/kotlinx-coroutines-core-jvm-1.8.1.jar:$LIB/gson-2.10.1.jar -d $OUT/classes $APP/java/com/dawoer/npullm/*.java $APP/java/com/dawoer/npullm/search/*.java $APP/java/com/dawoer/npullm/rag/*.java $APP/java/com/dawoer/npullm/speech/*.java $APP/java/com/dawoer/npullm/mcp/*.java $APP/java/com/dawoer/npullm/mcp/transport/*.java $APP/java/com/dawoer/npullm/mcp/tools/*.java $APP/java/com/dawoer/npullm/mcp/audio/*.java $APP/java/com/dawoer/npullm/mcp/access/*.java $APP/java/com/dawoer/npullm/mcp/shizuku/*.java $APP/java/com/dawoer/npullm/mcp/shell/*.java $APP/java/com/dawoer/npullm/mcp/ui/*.java $APP/java/com/dawoer/npullm/mcp/outbox/*.java $APP/java/com/dawoer/npullm/mcp/diag/*.java $APP/java/com/dawoer/npullm/mcp/notif/*.java $NANO_SRC
[ -f $OUT/classes/com/dawoer/npullm/MainActivity.class ] || { echo JAVAC_FAILED; exit 1; }
# vc205 门禁：编出来的 NanoHTTPD 必须带源码标记（否则又编的是 jar，中文写操作必坏）
[ -f $OUT/classes/fi/iki/elonen/NanoHTTPD.class ] || { echo VC205_NANO_CLASS_MISSING; exit 1; }
grep -Faq 'vc205-utf8-fallback-from-src' $OUT/classes/fi/iki/elonen/NanoHTTPD.class || { echo VC205_NANO_COMPILED_FROM_JAR; exit 1; }
# vc205: javac 21 会给非静态内部类构造器输出 MethodParameters（隐式 outer 参数名为空），
# R8 8.2.2 读该属性时对 null 参数名没防御 → d8 内部 NPE:
#   Error in NanoHTTPD$ClientHandler.class: Cannot invoke "String.length()" because "<parameter1>" is null
# 该属性只服务于反射 Parameter.getName()，剥掉不影响运行时。javac 21 用 -g:none / --release 8 都照样发，关不掉。
python3 $ROOT/tools/strip-methodparameters.py $OUT/classes/fi/iki/elonen
$JDK/javap -v -p $OUT/classes/fi/iki/elonen/NanoHTTPD\$ClientHandler.class | grep -q '^    MethodParameters:' && { echo VC205_NANO_MP_ATTR_REMAINS; exit 1; }
# vc257: 同坑新触发点——SpeechTts$StreamCb / SpeechStreamTask 等非静态字段类构造器
# 的 MethodParameters 隐式参数名为空 → d8 NPE。剥属性扩到 speech 全包。
python3 $ROOT/tools/strip-methodparameters.py $OUT/classes/com/dawoer/npullm/speech

echo "== d8 =="
$JDK/jar cf $OUT/classes.jar -C $OUT/classes .
# vc122: d8 multi-input — app classes + vendored jars in ONE dex pass
# vc162: sherpa-onnx API 类随主 dex（JNI .so 由 jniLibs 提供）
# vc205: nanohttpd 已在 classes.jar 里（源码编入），不再单独喂 jar
# vc261: d8 升级为 R8 9.6.3 的 D8——litertlm classes.jar 是 Java 25 字节码(class v69)，
# bt34 自带 d8 8.2.2 最高支持 v65 直接 NPE；R8 9.6.3 单遍合并所有输入，产物仍是 classes.dex。
[ -f $ROOT/tools/r8/r8-9.6.3.jar ] || { echo VC261_R8_JAR_MISSING; exit 1; }
[ "$(sha1sum $ROOT/tools/r8/r8-9.6.3.jar | cut -d' ' -f1)" = "09090b588cf8f8d2c7dcf3a785db3a9c40d62d5c" ] || { echo VC261_R8_JAR_BAD; exit 1; }
$JDK/java -cp $ROOT/tools/r8/r8-9.6.3.jar com.android.tools.r8.D8 --release --lib $AJ --min-api 29 --output $OUT/dex \
  $OUT/classes.jar $LIB/jsoup-1.17.2.jar $LIB/sherpa-onnx-1.12.15-classes.jar $LIB/kotlin-stdlib-1.9.24.jar $LIB/shizuku-api-13.1.0.jar $LIB/shizuku-provider-13.1.5.jar $LIB/shizuku-aidl-13.1.5.jar $ROOT/vendor-litert/classes.jar $ROOT/vendor-litert/litert-2.4.1-classes.jar $LIB/kotlinx-coroutines-core-jvm-1.8.1.jar $LIB/gson-2.10.1.jar
[ -f $OUT/dex/classes.dex ] || { echo D8_FAILED; exit 1; }
# vc265: gson vendored（litertlm 20+ 类引 com.google.gson，缺包=NoClassDefFoundError JsonArray→HTTP 400）
[ -f $LIB/gson-2.10.1.jar ] || { echo VC265_GSON_JAR_MISSING; exit 1; }
[ "$(sha256sum $LIB/gson-2.10.1.jar | cut -d' ' -f1)" = "4241c14a7727c34feea6507ec801318a3d4a90f070e4525681079fb94ee4c593" ] || { echo VC265_GSON_JAR_BAD; exit 1; }
N=$(grep -ac 'com/google/gson/JsonArray' $OUT/dex/classes.dex || true); [ "${N:-0}" -ge 1 ] || { echo VC265_GSON_NOT_IN_DEX; exit 1; }
# vc265 deferred-gate 作废（vc270 砍 ctxProbe），由 VC270_JS_CTXPROBE_CALL_REMAINS 反向接管

echo "== aapt2 compile res =="
$BT/aapt2 compile --dir $APP/res -o $OUT/res.zip

echo "== aapt2 link (variant=$VARIANT, appId=$APP_ID, label=$APP_LABEL) =="
# vc77: beta 变体用独立包名 + 桌面名。包名改在 manifest 文本上做（sed）。
# vc81 实锤修正：aapt2 对相对类名 .MainActivity 按 sed 后的 package= 展开
# （launchable-activity=com.dawoer.npullm.moe.MainActivity），而 dex 里只有
# com.dawoer.npullm.* → 装上点开即 ClassNotFoundException 闪退（vc78/vc80 都带病，
# vc77 只验 badging 包名没验类存在性故漏网）。修法=组件类名 sed 绝对化指向真实类。
# 仍禁用 --rename-manifest-package（R 常量与资源解析问题依旧）。
cp $APP/AndroidManifest.xml $OUT/AndroidManifest.xml
if [ "$VARIANT" = beta ]; then
  sed -i "s|package=\"com.dawoer.npullm\"|package=\"$APP_ID\"|; s|android:label=\"PocketOrca-LLM\"|android:label=\"$APP_LABEL\"|; s|android:name=\"\.MainActivity\"|android:name=\"com.dawoer.npullm.MainActivity\"|; s|android:name=\"\.ServerService\"|android:name=\"com.dawoer.npullm.ServerService\"|" $OUT/AndroidManifest.xml
  grep -q "package=\"$APP_ID\"" $OUT/AndroidManifest.xml || { echo MANIFEST_PACKAGE_INJECT_FAILED; exit 1; }
  grep -q "android:label=\"$APP_LABEL\"" $OUT/AndroidManifest.xml || { echo MANIFEST_LABEL_INJECT_FAILED; exit 1; }
  grep -q 'android:name="com.dawoer.npullm.MainActivity"' $OUT/AndroidManifest.xml || { echo MANIFEST_ACT_ABSOLUTE_FAILED; exit 1; }
  grep -q 'android:name="com.dawoer.npullm.ServerService"' $OUT/AndroidManifest.xml || { echo MANIFEST_SVC_ABSOLUTE_FAILED; exit 1; }
  ! grep -q 'android:name="\.MainActivity"\|android:name="\.ServerService"' $OUT/AndroidManifest.xml || { echo MANIFEST_RELATIVE_CLASS_REMAINS; exit 1; }
fi
$BT/aapt2 link -o $OUT/base.apk -I $AJ \
  --manifest $OUT/AndroidManifest.xml \
  -A $APP/assets \
  --min-sdk-version 29 --target-sdk-version 36 \
  --version-code $VC --version-name $VN \
  $OUT/res.zip

echo "== add dex =="
(cd $OUT/dex && zip -q $OUT/base.apk classes.dex)

echo "== pack native runtime into jniLibs =="
mkdir -p $OUT/lib/arm64-v8a
# --- htp engine (exec path, verified v1.1): launcher exe + htp tree + vendor closure ---
# launcher exe — MUST be named lib*.so for Android to extract it exec-ready
[ -f $SRC/libllamaserver.so ] || { echo MTP16_STAGE_MISSING; exit 1; }
cp $SRC/libllamaserver.so $OUT/lib/arm64-v8a/libllamaserver.so
# vendor closure + full-symbol libc++ (v1.2.3: exec 子进程两台通吃)
cp $ROOT/vendor-libs/libcdsprpc.so $ROOT/vendor-libs/libhidlbase.so \
   $ROOT/vendor-libs/libhardware.so $ROOT/vendor-libs/libutils.so \
   $ROOT/vendor-libs/libcutils.so $ROOT/vendor-libs/libbase.so \
   $ROOT/vendor-libs/libdmabufheap.so $ROOT/vendor-libs/libvmmem.so \
   $ROOT/vendor-libs/android.hardware.common-V2-ndk.so \
   $ROOT/vendor-libs/vendor.qti.hardware.dsp-V1-ndk.so \
   $OUT/lib/arm64-v8a/
cp $ROOT/vendor-libs/libc++.so $OUT/lib/arm64-v8a/libc++.so
# vc261: LiteRT-LM 自包含 JNI runtime（arm64-only，无第二 so）
# vc261 修正（1217 build-verify 实锤）：liblitertlm_jni.so 硬 NEEDED libLiteRt.so，
# AAR 里并没有——runtime 在 litert/litert-gpu 2.4.1 AAR 里（POM 实证），共 3 个 so。
[ -f $ROOT/vendor-litert/jni/arm64-v8a/liblitertlm_jni.so ] || { echo VC261_LITERT_SO_MISSING; exit 1; }
[ -f $ROOT/vendor-litert/jni/arm64-v8a/libLiteRt.so ] || { echo VC261_LITERT_RT_MISSING; exit 1; }
cp $ROOT/vendor-litert/jni/arm64-v8a/liblitertlm_jni.so $OUT/lib/arm64-v8a/
cp $ROOT/vendor-litert/jni/arm64-v8a/libLiteRt.so $OUT/lib/arm64-v8a/
cp $ROOT/vendor-litert/jni/arm64-v8a/libLiteRtClGlAccelerator.so $OUT/lib/arm64-v8a/
# full runtime: ggml/llama/mtmd/HTP skels + OpenCL stub
# copy non-htp-skel libs (htp skels come from htp-libs-16k, rebuilt 16KB-aligned)
# v1.2.3 NPU 修复（横跳终结）：恢复 libcdsprpc vendor 闭包 + 打包全量 libc++.so。
# 历史教训：带闭包(≤v1.1.9) S25 活/S23U 死（OneUI6.1 libc++ 缺符号）；去闭包
# (v1.2.0) S23U 活/S25 死（A15 linker namespace 不放行 vendor 库给 /data 二进制）。
# 根解 = 闭包 + 全符号 libc++.so（从 S25 /system/lib64 提取，2513 符号含
# _ZTVNSt3__114basic_ifstream），两台 exec 子进程都从 jniLibs 解析闭包依赖。
# libcdsprpc.so 必须自带：S25 上 ggml-hexagon dlopen("libcdsprpc.so") 在
# /data 二进制上下文不查 vendor（0907 S25 NPU 死因实锤）。
# 注：打包的 libc++.so 只进 exec 子进程链（soname=libc++.so，LD_LIBRARY_PATH
# 指向 nativeLibraryDir），app 进程不受影响（app 不带这个 NEEDED）。
for f in $SRC/*.so; do
  cp $f $OUT/lib/arm64-v8a/
done


# --- vc221r2: OpenCL 回退已撤销（1209 真机 A/B 实锤：b8c013d4 即含上游 56b9eb2
# 对齐修复；vc151 回退反而 ABI 断裂 SIGSEGV。乱码真根因=COOPK_DP4A 内核在
# Adreno 830 算错，由 Java 侧注入 GGML_OPENCL_COOPK_DP4A=0 修复，见
# LlamaServerManager.applyExecEnvPolicy）。此处仅校验 mtp16-stage 库 identity。
# --- vc221r2: OpenCL 门禁（vc248 起 md5 随 dynstr 改写而变，改为 SONAME+NEEDED
# 双断言；vc151 回退版会被上面的 OLD_*_STILL_PRESENT 与 llx SONAME 检查双杀）。
RE=$HOME/llama-apk/sdk/bt34/android-14/llvm-readelf
[ -x "$RE" ] || RE=readelf
OCL_SONAME=$($RE -d $OUT/lib/arm64-v8a/libggml-opencl.so | grep SONAME | sed 's/.*\[\(.*\)\]/\1/')
[ "$OCL_SONAME" = "libggml-opencl.so" ] || { echo VC248_OPENCL_SONAME_BAD: $OCL_SONAME; exit 1; }
echo "   opencl backend = mtp16-stage b8c013d4 内容 + llx 改写 (COOPK_DP4A disabled via env)"
# HTP skels: 0906 实测 16KB 重编版 (htp-libs-16k) 导致 NPU 引擎不可用，
# 回滚到 v0.4.3 验证过的原始 skel（4KB 对齐）。16KB 合规将随上游修复恢复。
# 备份的 16KB 版在 /tmp/htp16k-backup/ 与 G14 归档。
# --- v1.2.3: ocl/cpu engine = NDK verified runtime, JNI in-process ---
# 0907 v1.2.2 真机报告：Termux 血统旧栈(libggm*/libllm*)在 8G2 上乱码
# (S23U GPU 乱码) —— 全部移除，ocl 改链 NDK 运行时（v1.1 验证树）：
# JniServer 顺序加载 libggml-base→libggml→libggml-cpu→libggml-opencl→
# libllama→libmtmd→libllama-common→libllama-server-impl→libjnisrv。
# v1.2.4: libggml-opencl 的 DT_NEEDED 在打包后改写为 libOpenCL.so（见下方
# 补丁），JNI 加载经 sphal（manifest uses-native-library）命中真 Adreno
# 驱动；exec 子进程（cpu/htp）由 Java 侧预置 filesDir stub 符号链接兜底。
# --- JNI shim (NDK-built, links libllama-server-impl) ---
cp $ROOT/build/libjnisrv.so $OUT/lib/arm64-v8a/
# --- v1.3.6: libggml-opencl 为 CI preset 正统构建，DT_NEEDED/verneed 天生
# 即 libOpenCL.so（v1.2.4 的 dynstr 改写不再需要，锚点必失配故删除）。
# 只需改 stub SONAME libOCLstub.so -> libOpenCL.so（exec 子进程
# 「文件名+SONAME 双匹配」要求，vc37 教训；同长 11 字符就地改写）。
# GPU 真驱动（app 进程 sphal）不变：uses-native-library 通道命中 Adreno。
python3 - "$OUT/lib/arm64-v8a/libOCLstub.so" <<'PYOCL'
import sys
p2 = sys.argv[1]
d2 = open(p2, 'rb').read()
old = b'libOCLstub.so\x00'
n2 = d2.count(old)
assert n2 == 1, 'stub dynstr anchor not unique: %d' % n2
# 13B -> 13B 等长改写(11字符名补2个\x00), 短1字节会错位 ELF 尾部 section table
open(p2, 'wb').write(d2.replace(old, b'libOpenCL.so\x00\x00', 1))
print('   patched: stub SONAME -> libOpenCL.so (opencl 已是正统 NEEDED, 无需改写)')
PYOCL
RE=$HOME/llama-apk/sdk/bt34/android-14/llvm-readelf
[ -x "$RE" ] || RE=readelf
$RE -d $OUT/lib/arm64-v8a/libggml-opencl.so | grep -q 'NEEDED.*\[libOpenCL\.so\]' \
  || { echo OPENCL_NATIVE_NEEDED_MISSING; exit 1; }
# v1.4.0(vc73): 链接桩改为无版本脚本 stub（r29 vendor 桩不再存在），产物 verneed
# 无 OPENCL_1.x 条目属预期；运行时解析靠 NEEDED 文件名 + UND 符号（vc62~vc72 实证
# sphal 命中 Adreno 同机制）。verneed 断言换为 UND cl* 符号断言。
N_UND=$($RE --dyn-syms $OUT/lib/arm64-v8a/libggml-opencl.so 2>/dev/null | grep -c 'UND cl' || true)
[ "$N_UND" -ge 5 ] || { echo OPENCL_UND_SYMBOLS_MISSING; exit 1; }
echo "   opencl UND cl* symbols: $N_UND"
$RE -d $OUT/lib/arm64-v8a/libOCLstub.so | grep -q 'SONAME.*\[libOpenCL\.so\]' \
  || { echo STUB_SONAME_VERIFY_FAILED; exit 1; }
$RE -d $OUT/lib/arm64-v8a/libggml-opencl.so | grep -q 'libOCLstub' \
  && { echo OPENCL_PATCH_RESIDUE; exit 1; }
echo "   opencl dependency verify ok (native NEEDED + stub SONAME)"
[ -f $OUT/lib/arm64-v8a/libllamaserver.so ] || { echo NO_EXE; exit 1; }
[ -f $OUT/lib/arm64-v8a/libllama-server-impl.so ] || { echo NO_OCL_SRV; exit 1; }
[ -f $OUT/lib/arm64-v8a/libjnisrv.so ] || { echo NO_JNI_SHIM; exit 1; }


# --- vc162: speech (sherpa-onnx TTS) closure — 3 libs, onnxruntime 自带 onnx 闭包 ---
for f in $ROOT/vendor-libs-sherpa/*.so; do
  cp $f $OUT/lib/arm64-v8a/
done
[ -f $OUT/lib/arm64-v8a/libsherpa-onnx-jni.so ] || { echo SHERPA_JNI_MISSING; exit 1; }

N=$(ls $OUT/lib/arm64-v8a | wc -l)
echo "   native libs: $N"
# vc90: std=27 = staging 15 + vendor 10 + libc++ + jnisrv（RPC lrp 12 件随集群档移除；
# vc113/B: 全变体 bmoe 闭包 12 件 = 5 lbm 库 + lbmggml-hexagon + libbmoecli + libbmoehttp + 4 lbm skel）
[ $N -ge 27 ] || { echo TOO_FEW_LIBS; exit 1; }

# --- v1.4.0(vc74): bmoe engine (BigMoeOnEdge --session CLI, ProcessBuilder) ---
# vc105(1010): engine baseline switched to v0.28.0 (~/bmoe-work/dist, NDK r30, 374f562,
# 1007 S25-smoke-green line) — replaces the stale v0.24.0 build-android-p16 closure.
# NEW: bmoe-http-bridge packed as libbmoehttp.so (self-contained, zero libggml/libllama
# NEEDED -> no rename needed). Service-page MoE start = APK spawns bridge -> bridge spawns
# libbmoecli.so --session; bridge exposes OpenAI /v1 + /health on the user port with
# Bearer auth (BMOE_API_KEY) aligned with vc104 semantics.
# 16KB-page-size: dist binaries built with -Wl,-z,max-page-size=16384 (build-cli-android.sh).
# Equal-length dynstr rename: bmoe links libggml*/libllama* with the SAME names
# as the llama.cpp runtime above; bionic dual-matches "NEEDED name + SONAME" in
# one LD_LIBRARY_PATH, so the bmoe closure moves to libbm* names. All renames
# are equal-length (in-place .dynstr rewrite, vc62/vc73 technique; shorter
# corrupts the trailing section table — vc37 lesson).
# vc77: 仅 beta 变体打包 bmoe 闭包（std 三引擎版不携带）。
if [ "$BMOE_FLAG" = true ]; then
mkdir -p $OUT/bmoe-stage
# vc113/B: Hexagon 血液换装 (NPU prefill) — dist-hexagon 12 件（1012 编好：
# Phase1 exit0 / 16KB 对齐 / 无 i8mm / NEEDED 闭环 / 无 libcdsprpc DT_NEEDED /
# libc++_shared NEEDED 全 0 故不打包）。hexagon backend 随闭包换 lbm 名；
# 4 个 htp skel 以 lbm* 名入包（jniLibs 名字唯一），运行时由 BmoeServiceManager
# 还原真名到 cacheDir/bmoe-skels 并前置 ADSP_LIBRARY_PATH。
BMOE_DIST=$HOME/npu-llm-apk/bmoe-dist/dist-hexagon
cp $BMOE_DIST/bmoe-cli $OUT/bmoe-stage/libbmoecli.so
cp $BMOE_DIST/libggml.so \
   $BMOE_DIST/libggml-base.so \
   $BMOE_DIST/libggml-cpu.so \
   $BMOE_DIST/libllama.so \
   $BMOE_DIST/libllama-common.so \
   $BMOE_DIST/libggml-hexagon.so \
   $OUT/bmoe-stage/
cp $BMOE_DIST/libggml-htp-v73.so $BMOE_DIST/libggml-htp-v75.so \
   $BMOE_DIST/libggml-htp-v79.so $BMOE_DIST/libggml-htp-v81.so \
   $OUT/bmoe-stage/
# bridge is NOT rebuilt in dist-hexagon (self-contained, no ggml deps) — pick it from dist/
cp $HOME/npu-llm-apk/bmoe-dist/bmoe-http-bridge $OUT/bmoe-stage/libbmoehttp.so
bash $ROOT/rename-bmoe-libs.sh $OUT/bmoe-stage
cp $OUT/bmoe-stage/*.so $OUT/lib/arm64-v8a/
rm -rf $OUT/bmoe-stage

# --- vc247 (WP2): upstream bmoe-server closure (v0.55.1, ~/bmoe-work/upstream-vc247) ---
# jniLibs names get an sbm prefix: the real names (libggml/libllama/libmtmd/...)
# collide with the mtp16-stage llama.cpp libs in the SAME flat nativeLibraryDir.
# No dynstr rewrite: BmoeServiceManager RESTORES real names (copy) into
# cacheDir/bmoe-srv-dist, a dedicated LD_LIBRARY_PATH dir for the server
# process only. Renaming instead would break ggml backend discovery
# (ggml_backend_load_all scans files matching libggml-* by filename).
# Skels ship as sbmggml-htp-v7x (bridge's lbmlibggml-htp-v7x names taken) and
# are restored under real names in the same dist dir (fastrpc searches
# ADSP_LIBRARY_PATH by exact filename).
BMOE_SRV_DIST=$HOME/bmoe-work/upstream-vc247
SRV_STAGE=$OUT/bmoe-server-stage
mkdir -p $SRV_STAGE
cp $BMOE_SRV_DIST/libbmoe-server.so $SRV_STAGE/
for f in libggml.so libggml-base.so libllama.so libllama-common.so libmtmd.so libggml-hexagon.so; do
  cp $BMOE_SRV_DIST/$f $SRV_STAGE/sbm${f#lib}
done
N_CPU_ANDROID=$(ls $BMOE_SRV_DIST/libggml-cpu-android_*.so | wc -l)
[ "$N_CPU_ANDROID" -eq 7 ] || { echo VC247_CPU_ANDROID_VARIANTS_EXPECTED_7; exit 1; }
cp $BMOE_SRV_DIST/libggml-cpu-android_*.so $SRV_STAGE/
for v in 73 75 79 81; do cp $BMOE_SRV_DIST/libggml-htp-v$v.so $SRV_STAGE/sbmggml-htp-v$v.so; done
cp $SRV_STAGE/*.so $OUT/lib/arm64-v8a/
rm -rf $SRV_STAGE
# vc247 gates: server closure present（此刻尚未 sbm 改写，cpu 变体仍是旧名；
# sbm 改写由下方 vc248 rename 统一做并复验）
for f in libbmoe-server.so sbmggml.so sbmggml-base.so sbmllama.so sbmllama-common.so sbmmtmd.so sbmggml-hexagon.so \
         sbmggml-htp-v73.so sbmggml-htp-v75.so sbmggml-htp-v79.so sbmggml-htp-v81.so \
         libggml-cpu-android_armv8.0_1.so libggml-cpu-android_armv8.2_1.so libggml-cpu-android_armv8.2_2.so \
         libggml-cpu-android_armv8.6_1.so libggml-cpu-android_armv9.0_1.so libggml-cpu-android_armv9.2_1.so \
         libggml-cpu-android_armv9.2_2.so; do
  [ -f $OUT/lib/arm64-v8a/$f ] || { echo VC247_SERVER_CLOSURE_MISSING: $f; exit 1; }
done
[ -f $BMOE_SRV_DIST/libbmoe-server.so ] || { echo VC247_SRV_DIST_MISSING; exit 1; }
# Java side: engine switch + closure restore must be in the source
grep -Fq 'bmoe-srv-dist' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC247_SRV_DIST_DIR_MISSING; exit 1; }
grep -Fq 'serverNativeName' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC247_SRV_SKEL_RESTORE_MISSING; exit 1; }
grep -Fq '"server".equals(bmoeEngineMode())' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC247_ENGINE_SWITCH_MISSING; exit 1; }
grep -Fq '"--cache-mb"' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC247_CACHE_MB_ARG_MISSING; exit 1; }
grep -Fq '"--no-think"' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC247_NO_THINK_ARG_MISSING; exit 1; }
grep -Fq '"--moe-stream"' $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC247_MOE_STREAM_ARG_MISSING; exit 1; }
grep -Fq "vc253 (1216) 撤下" $APP/java/com/dawoer/npullm/BmoeServiceManager.java || { echo VC253_PREFILL_DEVICE_REVERT_MISSING; exit 1; }
echo "   bmoe-server closure packed: 18 libs"
else
echo "   (std variant: bmoe closure NOT packed)"
fi

# --- vc248: 双闭包 soname 隔离（bmoe-server exec 合法化 + ggml 扫描互不见） ---
# llama 档 cpu/opencl/hexagon 改 liblxgg 前缀；bmoe 闭包 lib→sbm（详 rename-libs-vc248.sh
# 头注）。必须在 bmoe 闭包拷入之后、打包之前跑。
bash $ROOT/rename-libs-vc248.sh $OUT/lib/arm64-v8a
# vc248: server exe DT_NEEDED 全 sbm 化且无裸 libggml/libllama 残留（防回归钉）
N_RES=$($RE -d $OUT/lib/arm64-v8a/libbmoe-server.so | grep -cE 'NEEDED.*\[lib(ggml|llama|mtmd)\]' || true)
[ "$N_RES" -eq 0 ] || { echo VC248_SERVER_EXE_RESIDUE; exit 1; }
N_SBM=$($RE -p .dynstr $OUT/lib/arm64-v8a/libbmoe-server.so | grep -cE 'sbm(ggml|llama|mtmd)' || true)
[ "$N_SBM" -ge 4 ] || { echo VC248_SERVER_EXE_SBM_MISSING; exit 1; }
CV_SONAME=$($RE -d $OUT/lib/arm64-v8a/sbmggml-cpu-android_armv9.2_2.so | grep SONAME | sed 's/.*\[\(.*\)\]/\1/' || true)
[ -z "$CV_SONAME" ] || [ "$CV_SONAME" = "sbmggml-cpu-android_armv9.2_2.so" ] || { echo VC248_CPU_VARIANT_SONAME_BAD: $CV_SONAME; exit 1; }
[ -f $OUT/lib/arm64-v8a/libggml-cpu-android_armv9.2_2.so ] && { echo VC248_OLD_CPU_VARIANT_PRESENT; exit 1; }
[ -f $OUT/lib/arm64-v8a/liblxgg-cpu.so ] || { echo VC248_LLX_CPU_MISSING; exit 1; }
[ -f $OUT/lib/arm64-v8a/liblxgg-opencl.so ] || { echo VC248_LLX_OPENCL_MISSING; exit 1; }
[ -f $OUT/lib/arm64-v8a/liblxgg-hexagon.so ] || { echo VC248_LLX_HEXAGON_MISSING; exit 1; }
[ -f $OUT/lib/arm64-v8a/libggml-cpu.so ] && { echo VC248_OLD_CPU_STILL_PRESENT; exit 1; }
[ -f $OUT/lib/arm64-v8a/libggml-opencl.so ] && { echo VC248_OLD_OPENCL_STILL_PRESENT; exit 1; }
[ -f $OUT/lib/arm64-v8a/libggml-hexagon.so ] && { echo VC248_OLD_HEXAGON_STILL_PRESENT; exit 1; }
for f in sbmggml-cpu-android_armv8.0_1.so sbmggml-cpu-android_armv8.2_1.so \
         sbmggml-cpu-android_armv8.2_2.so sbmggml-cpu-android_armv8.6_1.so \
         sbmggml-cpu-android_armv9.0_1.so sbmggml-cpu-android_armv9.2_1.so \
         sbmggml-cpu-android_armv9.2_2.so; do
  [ -f $OUT/lib/arm64-v8a/$f ] || { echo VC248_SBM_CPU_VARIANT_MISSING: $f; exit 1; }
done

(cd $OUT && zip -q -r base.apk lib)

echo "== zipalign =="
$BT/zipalign -f 4 $OUT/base.apk $OUT/aligned.apk

echo "== sign =="
$BT/apksigner sign --ks $KEYS --ks-pass pass:$KS_PASS --key-pass pass:$KS_PASS \
  --ks-key-alias $KEY_ALIAS \
  --out $ROOT/app-release.apk $OUT/aligned.apk
$BT/apksigner verify $ROOT/app-release.apk && echo VERIFY_OK

# vc77: 变体产物命名。std → AnNPU-LM-v1.4.0-vc$VC-release.apk（包名不变）；
# beta → PocketOrca-LLM-Moe-Beta-v1.4.0-vc$VC-release.apk（独立包名可共存）。
if [ "$VARIANT" = beta ]; then
  mv $ROOT/app-release.apk $ROOT/PocketOrca-LLM-Moe-Beta-v$VN-vc$VC-release.apk
  echo "== beta artifact: PocketOrca-LLM-Moe-Beta-v$VN-vc$VC-release.apk =="
  ls -la $ROOT/PocketOrca-LLM-Moe-Beta-v$VN-vc$VC-release.apk
else
  mv $ROOT/app-release.apk $ROOT/AnNPU-LM-v$VN-vc$VC-release.apk
  echo "== std artifact: AnNPU-LM-v$VN-vc$VC-release.apk =="
  ls -la $ROOT/AnNPU-LM-v$VN-vc$VC-release.apk
fi
