# One Bridge 設計文件

> 讓 Claude 在手機上也能像在電腦上用 Chrome 擴充功能一樣：**看得到畫面、點得到東西、打得了字、錄得了影**。

## 1. 目標與非目標

| 目標 | 說明 |
|---|---|
| 看 | 截圖、讀取畫面元素樹（等同 Chrome 版的 `read_page`）、搜尋元素 |
| 操作 | 點擊、長按、滑動、捲動、輸入文字（含中文/emoji）、系統鍵、開 App、開網址 |
| 錄影 | 短時間逐格觀察（免授權），以及完整 MP4 錄影（使用者授權後）並抽影格給 Claude |
| 通用 | 用標準 **MCP**（Model Context Protocol）提供能力，Claude Code、claude.ai 自訂連接器、自己用 Claude API 寫的 agent 都能接 |
| 安全 | 使用者隨時可暫停、敏感 App 可封鎖、Claude 不能代按權限/錄影授權、所有操作留紀錄 |

非目標：root、繞過 Android 的 FLAG_SECURE（銀行 App 的防截圖）、代替使用者授予系統權限。

## 2. 平台選擇：先做 Android

| | Android | iOS |
|---|---|---|
| 操作其他 App | ✅ 無障礙服務 `dispatchGesture()` | ❌ App 沙盒不允許 |
| 讀取其他 App 的畫面結構 | ✅ 無障礙節點樹 | ❌ |
| 截圖 | ✅ API 30+ `takeScreenshot()`，免額外授權 | ⚠️ 只能 ReplayKit 錄影，且無法操作 |
| 可行替代 | — | 需電腦 + Xcode 跑 WebDriverAgent/XCUITest，屬「電腦控制手機」，列入未來規劃 |

所以第一版是 **Android 11（API 30）以上**的 App。

## 3. 架構

```
┌──────────────────────── Android 手機 ────────────────────────┐
│  One Bridge App                                              │
│  ┌──────────────────── BridgeService ─────────────────────┐  │
│  │  (AccessibilityService，由系統綁定，關掉即失去所有能力)   │  │
│  │                                                        │  │
│  │  ToolRegistry ── UiTree（節點樹 + ref）                  │  │
│  │      │       ── 手勢 dispatchGesture / 系統鍵            │  │
│  │      │       ── takeScreenshot()                       │  │
│  │      │       ── RecordingManager ─▶ ScreenRecordService │  │
│  │      │                            (MediaProjection→MP4) │  │
│  │  SafetyGuard（暫停 / 封鎖 / 受保護 App / 操作紀錄）       │  │
│  │      │                                                 │  │
│  │  McpRouter（JSON-RPC：initialize, tools/list, tools/call）│  │
│  │      ├── LocalMcpServer  HTTP :8765 /mcp  ◀─────────────┼──┼── A. USB adb forward / 同 Wi-Fi
│  │      └── RelayClient     WebSocket 連出 ─────────────────┼──┼──┐
│  │  SessionOverlay：右上角「Claude 連線中 ‖」可點擊暫停      │  │  │
│  └────────────────────────────────────────────────────────┘  │  │
└──────────────────────────────────────────────────────────────┘  │
                                                                  ▼
                              B. relay/（Node，放在 HTTPS 後面）  wss://…/phone
                                      ▲  POST https://…/mcp
                                      │
            Claude Code ／ claude.ai 自訂連接器 ／ Claude API MCP connector
```

### 為什麼 MCP 伺服器放在手機上
- Claude 生態系（Claude Code、claude.ai、Claude API 的 MCP connector）都已支援 MCP，手機只要「變成一個 MCP 伺服器」就能被任何 Claude 使用，不必為每種用戶端各寫一套。
- 截圖、元素樹都在手機本機產生，延遲最低。

### 兩種連線方式
| | A. 本機 | B. 中繼 |
|---|---|---|
| 適合 | 電腦上的 Claude Code | claude.ai（網頁/手機 App）、雲端 agent、外出時 |
| 網路 | `adb forward` 或同一個 Wi-Fi | 手機主動連出，穿透 NAT / 行動網路 |
| 預設安全 | 只綁 127.0.0.1 + Bearer 金鑰 + 拒絕瀏覽器 Origin | 兩組金鑰（手機 DEVICE_TOKEN、Claude CLIENT_TOKEN），只接受 wss:// |

## 4. 需要的權限

| 權限 | 用途 | 如何取得 |
|---|---|---|
| 無障礙服務 | 手勢、節點樹、截圖、畫面標示 | 使用者在「設定 > 無障礙」手動開啟（Google Play 上架需說明用途） |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` + MediaProjection | 完整 MP4 錄影 | 每次錄影由使用者在系統對話框按「開始」 |
| `POST_NOTIFICATIONS` | 錄影通知與「停止」按鈕 | 執行時要求 |
| `INTERNET` | MCP 伺服器、中繼連線 | 自動 |
| `<queries>` LAUNCHER | 列出可開啟的 App | 宣告即可（不用 `QUERY_ALL_PACKAGES`） |

不需要 root、不需要「顯示在其他應用程式上層」（標示使用 `TYPE_ACCESSIBILITY_OVERLAY`）。

## 5. 工具（對照 Chrome 版 Claude）

| One Bridge 工具 | Chrome 版對應 | 說明 |
|---|---|---|
| `screenshot` | computer → screenshot | JPEG，長邊預設 1280px |
| `read_screen` | read_page | 節點樹，每個元素有 ref、中心座標、尺寸、狀態 |
| `find` | find | 依文字/說明/提示/resource id 搜尋 |
| `tap` / `long_press` | computer → left_click | 可用 ref（優先，走 `ACTION_CLICK`）或座標 |
| `swipe` / `scroll` | computer → scroll / drag | |
| `type_text` | computer → type / form_input | `ACTION_SET_TEXT`，不經輸入法，中文無礙；可 `submit` |
| `press_key` | computer → key | back / home / recents / notifications … |
| `open_url` | navigate | 只允許 http(s)，可指定 `com.android.chrome` |
| `open_app` / `list_apps` | tabs_create 類比 | |
| `record_frames` | gif_creator | 每秒最多 3 張截圖，最長 15 秒，免授權 |
| `start_recording` / `stop_recording` | — | MediaProjection 錄 MP4，停止時平均抽 0–20 張影格回傳 |
| `wait` / `device_info` | — | |

所有「操作」類工具都可帶 `screenshot_after: true`，一次來回就拿到操作後畫面，減少延遲。

### 座標系統
Claude 看到的截圖是縮放過的（例如 1080×2400 → 576×1280）。**所有工具的座標、以及 `read_screen` 回報的位置都是截圖座標**，手機端負責換算回實際像素，Claude 不必自己算。

## 6. 錄影：為什麼回傳影格而不是影片

Claude 讀的是圖片，不是影片檔。所以：
1. **`record_frames`**（推薦）：直接連續截圖，回傳帶時間戳的影格序列，適合看動畫、載入過程、短影片片段。
2. **`start_recording` → `stop_recording`**：真正的 MP4 存在手機（`Android/data/com.one.bridge/files/Movies/`），同時平均抽影格給 Claude。適合長時間錄製或使用者需要保留影片。

Android 規定 MediaProjection 每次都要使用者同意（Android 14 起授權只能用一次）。等待授權期間 SafetyGuard 會拒絕所有操作工具，**Claude 無法自己按下「開始」**。

## 7. 安全模型

| 威脅 | 對策 |
|---|---|
| 未授權的人連上手機 | 32 bytes 隨機金鑰（可重新產生）、常數時間比對；本機預設只綁 127.0.0.1；拒絕帶 Origin 的瀏覽器請求（防 DNS rebinding）；中繼只接受 wss:// |
| Claude 做出使用者不想要的事 | 右上角常駐標示，一點即暫停；暫停時連截圖都拒絕；伺服器 instructions 要求付款、轉帳、刪除、對外發訊息前必須先在對話中取得使用者確認 |
| 敏感 App（銀行、密碼管理器） | 使用者封鎖清單：不能截圖、元素樹中隱藏、不能操作、不能開啟；FLAG_SECURE 畫面系統本來就無法截取 |
| Claude 自己提升權限 | 權限控制器、安裝程式、One Bridge 本身為受保護 App，Claude 不能在其中操作；錄影授權只能由使用者按 |
| 事後追查 | 每次工具呼叫寫入 `audit.log`（輸入文字只記長度），App 內可查看 |
| 提示注入（網頁/訊息內容誘導 Claude） | 畫面內容一律視為資料；高風險動作需使用者確認；使用者可隨時暫停 |

## 8. 已知限制
- 遊戲、Flutter/Canvas 類自繪 UI 的元素樹可能是空的 → 改用截圖 + 座標。
- 系統截圖頻率約每秒 3 張，`record_frames` 因此限制在 3 fps。
- 右上角標示本身會擋住其下方約 1×4 公分的點擊區域。
- 部分廠牌 ROM 會在背景殺掉無障礙服務，需要把 One Bridge 加入電池最佳化白名單。
- iOS 不支援（見第 2 節）。

## 9. 未來規劃
1. **手機內建 agent 模式**：在 App 內直接輸入任務，App 用 Claude API（Anthropic Java SDK）自己跑「截圖 → 決策 → 操作」迴圈，不需要電腦或中繼伺服器。
2. **逐步確認模式**：每個操作先在手機上跳出「允許 / 拒絕」。
3. 讀取通知、剪貼簿（受 Android 10+ 限制，需前景）。
4. iOS：電腦端 WebDriverAgent 版本。
