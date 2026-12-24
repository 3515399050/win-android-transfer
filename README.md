# win-Android互传

面向 **Android 手机（服务端） + Windows 浏览器（客户端）** 的轻量局域网文件与文本互传工具。

## 已实现功能（MVP）

- **连接与安全**
  - 同一 Wi-Fi / 手机热点下免装电脑客户端，浏览器打开 `http://<手机IP>:8080`（端口占用自动顺延至 `8081..8090`）
  - 6 位数字配对码或带临时令牌的二维码配对，连续输错 5 次自动锁定 15 秒
  - `HttpOnly` + `SameSite=Strict` 会话 Cookie，内存会话模式（停服即清空会话与消息）
- **双向互传**
  - 电脑 → 手机：拖拽或选择多文件流式上传，自动保存至 `Download/互传`，重名自动追加 `(1)`
  - 手机 → 电脑：App 内多选文件，或从相册/微信/文件管理器通过系统“分享到”菜单（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）发送；电脑端实时显示待下载列表，支持单文件下载、“全部下载”及可选“收到后自动下载”开关
  - 双向文本消息：支持实时推送与一键复制
- **可靠性与安全防护**
  - 实时进度、传输速度、手动取消，取消或失败自动清理 `MediaStore` `IS_PENDING` 临时文件
  - 流式 SHA-256 校验（浏览器端 `<= 64 MB` 预计算并在 HTTP 局域网环境自带纯 JS 实现）
  - 文件名路径穿越清洗、Windows 保留名/非法字符处理、Android 10+（`minSdk 29`）`MediaStore` 分区存储
  - Android 前台服务（`dataSync`）+ `WifiLock` 保活，防息屏断流

## 目录结构

```text
.
├── app/
│   ├── src/main/java/com/huchuan/app/
│   │   ├── core/       # 数据模型、文件名清洗、重名策略、配对限流、SHA-256、IP 选择、内存会话
│   │   ├── server/     # Ktor 内嵌服务、流式上传/下载、WebSocket、静态资源提供
│   │   ├── storage/    # MediaStore 写入器、Outgoing URI 读取与校验
│   │   ├── service/    # 前台服务与共享状态
│   │   └── ui/         # Jetpack Compose 界面、二维码生成、深浅色主题
│   ├── src/main/assets/web/  # 零构建依赖的原生 HTML/CSS/JS 网页端
│   └── src/test/             # Kotlin/JVM 与 Ktor 路由单元测试
├── tests/web/                # Node.js 内置 test runner 单测、契约测试与本地模拟服务端
└── .github/workflows/android.yml
```

## 本地运行与测试

### 1. 运行网页端与接口契约测试（无需 Android SDK）

```powershell
node --test tests/web/helpers.test.mjs tests/web/server-contract.test.mjs
```

### 2. 在 Windows 浏览器预览真实网页界面

```powershell
node tests/web/mock-server.mjs
```

启动后打开 `http://127.0.0.1:8080`，输入默认配对码 `123456` 即可体验上传、下载、消息、深浅色主题。

### 3. 编译 Android APK 与运行 JVM 单测

- **方式 A（推荐，免本地装 SDK）**：推送到 GitHub 后，`Android CI` workflow 会自动运行 Node.js 测试、Gradle JVM 单元测试，并构建上传 `win-android-transfer-debug` APK 产物。
- **方式 B（本地编译）**：安装 **Android Studio**（或 **JDK 17 + Android SDK Platform 35 + Gradle 8.10.2**）后执行：

```powershell
gradle testDebugUnitTest assembleDebug
```

输出 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

## 跨网 WebRTC P2P 模式（v0.2.0）

手机和电脑不在同一局域网时，可通过轻量 **Go 信令容器（常驻内存约 8–15 MB）** 交换 SDP/ICE，建立 **WebRTC DataChannel** 点对点直连（**文件传输不占云服务器带宽**）。

### 1. 服务器部署（已有 Docker + 宝塔面板）

镜像由 GitHub Actions 预构建并推送至 GHCR（`ghcr.io/3515399050/win-android-signaling:latest`），**无需在服务器上 `docker build`**。

1. 将仓库中的 `signaling-server/docker-compose.yml` 上传到服务器目录（如 `/opt/win-android-signaling/`）并启动：
   ```bash
   cd /opt/win-android-signaling
   docker compose up -d
   ```
   容器默认只监听 `127.0.0.1:8787`，内存限制 `32m`。
2. 在 **宝塔面板** → 网站 → 新建站点绑定你的域名 → 开启 **Let's Encrypt 免费 SSL（强制 HTTPS）**。
3. 在该站点配置中加入 [signaling-server/deploy/bt-nginx.conf](signaling-server/deploy/bt-nginx.conf) 里的 `/ws` 与 `/` 反向代理规则并重载 Nginx。
4. （可选）如遇对称 NAT / 严苛企业网打洞失败，再填写 `TURN_URLS`、`TURN_SECRET`、`TURN_REALM` 并执行：
   ```bash
   docker compose --profile turn up -d
   ```
   同时放行 `3478/TCP+UDP` 与 `49160-49200/UDP`。

### 2. 使用方式

1. 手机打开 **win-Android互传** → 顶部切换到 **跨网 P2P** → 输入 `https://你的域名` → 点击 **创建跨网房间**。
2. 电脑浏览器直接打开手机显示的链接（`https://你的域名/?room=123456`），或打开 `https://你的域名` 输入 6 位房间码。
3. 顶部显示 **已连接 · P2P 直连**（或 **TURN 中继**）后即可互传文件和文本。

## 使用与排障提示

- 若手机存在多个 IPv4（如热点与 Wi-Fi），可在 App 局域网连接卡片顶部切换候选地址并点“刷新地址”。
- 首次从系统“分享”菜单发往电脑时，若服务未启动会自动拉起前台服务并保留待发送文件；部分临时分享 URI 仅在当前进程存活期间有效。
- 校园网/公共 Wi-Fi 若开启 AP 隔离导致电脑无法打开手机局域网地址，可改用手机热点或切换到 **跨网 P2P** 模式。
- 断点续传与持久化历史记录规划在后续版本。
