# mico-x08a-toolkit

小爱触屏音箱 **X08A**（Android 9 / arm32 / Magisk）增强工具：

- **LSPosed 模块**：桌面「我的应用」显示全部已安装应用、真实图标；屏保自定义图片/文字/点击跳转；网页远程控屏。
- **Cloudflare Worker 控制台**：上传图片、每张图独立文字与链接、实时下发、远程 root Shell、应用管理、实时控屏。

> 不修改、不重签原桌面 APK，全部通过运行时 Hook 实现。

## 功能

| 模块 | 功能 |
| --- | --- |
| 我的应用 | 合并所有可启动应用（含 adb 侧载），回填 PackageManager 图标，支持隐藏指定应用 |
| 屏保 | 原生数据注入（默认）/ 全屏覆盖两种模式；多图；每张图独立标题、副标题、跳转链接；可一键恢复小米原画报 |
| 实时下发 | Worker 使用 Durable Object 长轮询，网页保存后 1 秒内到达设备，替代原来的 30 秒轮询 |
| 远程 Shell | 网页输入命令，设备以 `su -c` 执行并回传输出；需要单独的二级密码 `SHELL_PASSWORD` |
| 应用管理 | 设备上报已安装应用，网页勾选隐藏/恢复，远程启动应用 |
| 远程控屏 | 网页实时查看音箱画面，点击/滑动/返回/主页/最近任务；使用 root `screencap` + `input`，约 1 秒一帧 |
| 默认浏览器 | 图片链接中的网页优先用已安装的 Via（`mark.via`）打开，未安装时才回退系统浏览器 |

## 架构

```
浏览器 ──HTTPS──> Cloudflare Worker ──> KV（图片 / 配置）
                        │
                        └─ Durable Object（实时长轮询 + Shell 队列）
                                    ▲
                                    │ /api/poll 长轮询
                          LSPosed 模块（com.xiaomi.micolauncher 进程）
```

- 设备启动后读取本地缓存，再连接 `/api/poll`；网页保存配置或提交 Shell 命令时，Worker 立即唤醒长轮询请求。
- 图片仍存放在你自己的 Cloudflare KV 中，Worker 不依赖任何第三方图床。

## 目录

```
module/            LSPosed 模块（Java 源码、Xposed API stubs、构建脚本）
  src/             com.trae.micohook.MicoHook
  stubs/           编译期 Xposed API（不打包进 APK）
  build.sh         使用 Android SDK + JDK8 编译、dex、签名
site/              Cloudflare Worker
  src/index.js     Worker + Durable Object
  src/admin.html   控制台页面
  src/default.jpg  无图片时的兜底图
  wrangler.toml    KV / Durable Object 绑定
```

## 部署控制台

前置：Node.js、Cloudflare 账号、已安装 `wrangler`。

```bash
cd site
npx wrangler login
npx wrangler kv namespace create SCREEN_KV   # 把返回的 id 填到 wrangler.toml
npx wrangler secret put ADMIN_PASSWORD       # 控制台登录密码
npx wrangler secret put SHELL_PASSWORD       # Shell 二级密码（务必设置）
npx wrangler deploy
```

`wrangler.toml` 中的 `PUBLIC_ORIGIN` 改成你的自定义域；没有自定义域时删除该行，Worker 会使用请求域名。

首次部署会自动创建 Durable Object 命名空间（`new_sqlite_classes` 迁移）。本地开发：

```bash
npx wrangler dev
```

## 编译 / 安装模块

需要 JDK 8 和 Android 9 SDK（包含 `android.jar`、`aapt`、`zipalign`、`apksigner`、`lib/d8.jar`）。

```bash
cd module
ANDROID_SDK=/path/to/android-9 \
JAVA8_HOME=/path/to/jdk8/bin \
KEYSTORE=/path/to/your.jks \
./build.sh
```

安装 APK 后在 LSPosed 中启用模块，作用域勾选 `com.xiaomi.micolauncher`，重启音箱。

同一签名才能覆盖安装；首次使用远程 Shell 时，Magisk 可能会弹窗请求给「小米桌面」root 权限，请允许。

## 网页使用

- **屏保**：上传图片；卡片内可分别填写标题、副标题、点击链接；「保存这张图的文字」。总开关关闭或删光图片会在几秒内恢复小米原画报。
- **点击跳转**：链接支持网页与「指定应用的指定页面」，每张图可单独填写，留空则用全局链接：
  - 网页：`https://example.com`
  - 应用 Scheme：`bilibili://video/123`
  - 指定组件：`com.example.app/.MainActivity?key=value`（参数会作为 Intent extras 传入）
  - Android Intent：`intent://…#Intent;scheme=…;package=…;end`（需模块 2.0.3 及以上；旧版原生会提前拦截并提示「页面请求异常」）
  - 裸包名：`com.example.app`（打开该应用默认入口）
  - 2.5.1 起还会主动拦截原生对非 `intent://` 链接误报的「页面请求异常」提示，并按上述规则打开链接；网页链接优先 Via，Via 不可用时回退任意浏览器。
- **渲染方式**：`原生注入` 更自然，直接替换原画报数据；`全屏覆盖` 作为兜底。两种模式都支持上述应用跳转。
- **远程 Shell**：输入二级密码后执行命令，支持 Ctrl/Cmd + Enter。输出最多 32 KB，单条命令最长等待 60 秒。
- **应用管理**：设备首次连接及点击「让音箱重新上报应用」后，网页显示应用列表；取消勾选即从「我的应用」隐藏。
- **控屏**（2.5.0+）：点「开启控屏」后页面实时显示音箱画面；在画面上单击=点击，按住拖动=滑动；底部按钮对应返回、主页、最近任务。关闭页面会自动关闭控屏，节省设备性能。
- **默认 Via**：图片链接填 `https://...` 时，设备若已安装 Via 会直接用 Via 打开；未安装则回退系统浏览器。应用 Scheme / `intent://` / 组件链接仍按原规则处理。

## 安全说明

- **远程 Shell 等于设备的 root 权限**。`SHELL_PASSWORD` 是第二道密码，请使用强密码，不要公开控制台地址。
- `ADMIN_PASSWORD`、`SHELL_PASSWORD` 只保存在 Cloudflare Secret 中，不写入仓库。
- 建议为 Cloudflare API Token 设置最小权限并定期轮换。
- 模块只信任 HTTPS 控制台下发的命令；如控制台域名被劫持，设备会执行恶意命令，请妥善保管域名与 Cloudflare 账号。

## 主要接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/device.json` | 当前设备配置（兼容旧版） |
| GET | `/api/poll?since=&shellSince=` | 长轮询（20 秒），返回配置与待执行 Shell |
| POST | `/api/shell-result` | 设备回传 Shell 结果 |
| POST | `/api/device/apps` | 设备上报应用列表 |
| POST | `/api/shell` | 提交 Shell 命令（`X-Shell-Password`） |
| GET | `/api/shell/list` | Shell 队列与历史 |
| POST | `/api/apps/hidden` | 保存隐藏应用列表 |
| POST | `/api/apps/launch` | 远程启动应用（需二级密码） |
| POST | `/api/screen/frame` | 设备上传屏幕 JPEG 帧（设备鉴权） |
| GET | `/api/screen/poll?since=` | 设备长轮询控屏指令（设备鉴权） |
| GET | `/api/screen.jpg` | 网页获取最新屏幕帧（需登录） |
| POST | `/api/screen/active` | 开关控屏（需登录） |
| POST | `/api/screen/input` | 下发点击/滑动/按键（需登录） |

## 常见问题

### 执行 Shell 提示 `Permission denied` / 开机弹出「『桌面』请求超级用户权限」

- 这是 Magisk 的 root 授权窗口：模块以「小米桌面」的进程执行 `su`，首次执行必须由你在音箱屏幕上点「允许」。
- 若之前点过「拒绝」：打开 Magisk → 超级用户 → 找到「桌面」→ 改为允许，再重新执行命令。
- 2.0.1 起会把已执行的命令 ID 持久化，并只在主进程执行 Shell，因此重启不会重复执行旧命令、也不会重复弹授权窗口。
- 单条命令最长等待 60 秒（留出在音箱上点授权的时间）。

## 已知限制

- 仅验证于 X08A / Android 9 / LSPosed 1.9.2；其他机型类名可能不同。
- 原生注入依赖 `Picture.Pictorial` 字段；系统大版本升级后可能失效，可切换到全屏覆盖。
- Shell 依赖 Magisk `su`；授权一次后 Magisk 会记住该 UID，通常不再询问。
