# One Bridge — 讓 Claude 操作你的 Android 手機

One Bridge 是一個 Android App，把手機變成一個 **MCP 伺服器**，讓 Claude 能像在電腦上使用 Chrome 擴充功能一樣：

- 📸 **截圖**、讀取畫面元素樹（含 ref，可直接點擊）
- 👆 **操作**：點擊、長按、滑動、捲動、輸入文字（中文 OK）、返回/主畫面、開 App、開網址
- 🎬 **錄影**：連續截圖給 Claude 看，或錄成 MP4 並抽影格回傳
- 🛡️ **安全**：右上角常駐「Claude 連線中」標示一點即暫停、敏感 App 封鎖清單、操作紀錄

完整設計見 [docs/DESIGN.md](docs/DESIGN.md)。

```
android/   Android App（Kotlin，minSdk 30 / Android 11+）
relay/     選用的中繼伺服器（Node），讓雲端的 Claude 也能連到手機
docs/      設計文件
```

## 1. 安裝 App

用 Android Studio 開啟 `android/`，或：

```bash
cd android && ./gradlew assembleDebug
```

```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

開啟 One Bridge →「① 開啟無障礙設定」→ 啟用 **One Bridge**。畫面右上角出現綠色「Claude 連線中」即完成。

## 2. 連接 Claude

### A. 電腦上的 Claude Code（USB）

```bash
adb forward tcp:8765 tcp:8765
```

```bash
claude mcp add --transport http phone http://127.0.0.1:8765/mcp --header "Authorization: Bearer <App 上的連線金鑰>"
```

App 內「複製 Claude Code 連線指令」會直接幫你填好金鑰。之後在 Claude Code 說「用手機打開 Chrome 搜尋今天天氣並截圖給我」即可。

### B. claude.ai / 外出時（中繼伺服器）

1. 把 `relay/` 部署到有 HTTPS 的地方（Cloudflare Tunnel、Fly.io、自己的 VPS + Caddy…）：

   ```bash
   cd relay && npm install
   ```

   ```bash
   DEVICE_TOKEN='<App 上的連線金鑰>' CLIENT_TOKEN='<另一組長隨機字串>' npm start
   ```

2. 手機 App →「連線方式 B」→ 勾選啟用，填 `wss://你的網域/phone` → 儲存並套用。
3. Claude 端連 `https://你的網域/mcp`，金鑰用 `CLIENT_TOKEN`：
   - Claude Code：`claude mcp add --transport http phone https://你的網域/mcp --header "Authorization: Bearer <CLIENT_TOKEN>"`
   - 只能填網址的用戶端（例如 claude.ai 自訂連接器）：`https://你的網域/mcp/<CLIENT_TOKEN>`（網址本身即密碼，請勿外流）

## 3. 工具一覽

`device_info`、`screenshot`、`read_screen`、`find`、`tap`、`long_press`、`swipe`、`scroll`、`type_text`、`press_key`、`list_apps`、`open_app`、`open_url`、`wait`、`record_frames`、`start_recording`、`stop_recording`

座標一律使用**截圖座標**；操作類工具可加 `screenshot_after: true` 直接取得操作後畫面。

## 4. 安全提醒

- 連線金鑰等同手機的遙控器，請勿分享；懷疑外流就按「重新產生」。
- 把銀行、證券、密碼管理器加入封鎖清單。
- Claude 無法代你授予權限、無法自己按下錄影授權、無法操作 One Bridge 本身。
- 所有操作都記錄在 App 內「查看 Claude 操作紀錄」。

## 開發

```bash
cd relay && npm test
```
