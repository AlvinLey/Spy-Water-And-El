# SpyWE · 安卓版构建说明

## 这个目录是什么

把原来跑在 Windows 上的水电余量监控改成**手机自己跑**的安卓 App。

关键设计：**Web 面板前端原样复用**。

- `assets/public/` 就是原来的 `meter-monitor/public/`（index.html / app.js / style.css / 两张二维码），**一个字节都没改**
- App 内部起一个只监听 `127.0.0.1:8770` 的迷你 HTTP 服务，WebView 加载它
- 因此 `app.js` 里那些 `fetch('/api/state')`、`POST /api/schedule` 全部照旧工作

这样保住了已经调好的全部界面逻辑（当天累计用量曲线、点线段看区间、计划增删、充值补录），不用重写。

## 技术选型（为什么是这个组合）

| 决定 | 原因 |
|---|---|
| **Java 而非 Kotlin** | 少一层 Kotlin 插件/版本耦合，CI 构建面最小 |
| **零第三方依赖** | 抓取用 `HttpURLConnection`、JSON 用系统 `org.json`、通知用系统 `Notification.Builder`。不引 OkHttp / AndroidX / Room |
| **前台服务 + 常驻通知** | 息屏后还能按计划抓取，这是安卓唯一认可的长期后台机制 |
| **minSdk 26** | 直接用 `java.time`，不需要 core library desugaring（手机是 Android 13 / API 33） |
| **只绑 127.0.0.1** | 手机浏览器能看，同一个 WiFi 下别人打不开（面板上有表号、住址、充值二维码） |

## 当前进度

**第 1 步：打通链路（已完成代码，待 CI 验证）**

- [x] Gradle 工程 + CI workflow
- [x] 前台服务 + 常驻通知（每 60 秒更新存活时长）
- [x] 本地 HTTP 服务（静态资源 + `/api/*` 骨架）
- [x] WebView 加载面板
- [x] 开机自启（BootReceiver）
- [x] 安卓 13 通知权限 + 电池白名单引导
- [ ] 抓取与解析（OkHttp 等价物 + 正则）
- [ ] 查询计划（`schedule.js` 的移植）
- [ ] 存储（readings / settings / schedule / recharges 四个 JSON）
- [ ] 用量与充值断点计算（`summarize()` 的移植）
- [ ] 余额告警通知
- [ ] 手机竖屏适配（现在面板按桌面宽度排版）

**第 1 步装上去你会看到**：App 能启动、通知栏有常驻的「SpyWE 已运行 N 分钟」、面板能打开，但里面是**空态**（没有表、没有曲线）。这是预期的——它验证的是构建链路和前后台通路，不是业务。

## 怎么出 apk（GitHub Actions）

本机没有 Java 17 / Android SDK，所以用云端编译。需要一个 GitHub 账号。

### 1. 建仓库并推送

仓库根目录是 `D:\Spy Syetem`（`.github/workflows/` 和 `android/` 都在这层）。

```cmd
cd /d "D:\Spy Syetem"
git init
git add .
git commit -m "SpyWE android scaffold"
git branch -M main
git remote add origin https://github.com/你的用户名/你的仓库名.git
git push -u origin main
```

推送时会要账号密码：**密码位置填 Personal Access Token**（GitHub 已不支持直接用登录密码）。

生成方式：GitHub → Settings → Developer settings → Personal access tokens → Tokens (classic)
→ Generate new token → 勾选 `repo` → 复制那串 `ghp_...` 当密码粘贴。

### 不想用命令行 / 没有 git 的话

GitHub 网页也能上传，全程不碰命令行：

1. 网页上 New repository → 建一个**私有**仓库（面板里有表号住址，别公开）
2. 进去点 **Add file → Upload files**
3. 把 `android` 和 `.github` 这两个文件夹拖进去（注意 `.github` 是隐藏目录，要在资源管理器里勾选「显示隐藏项目」才看得到）
4. Commit changes

之后同样去 Actions 等构建。缺点是以后改文件要一个个手传，所以我建议还是用 git。

### 2. 等构建

推送后进仓库的 **Actions** 标签，`build-apk` 会自动跑（约 3–6 分钟，首次要下 Gradle 和 AGP 会慢一些）。

成功标志：绿色对勾 → 点进这次运行 → 页面底部 **Artifacts** → `spywe-debug-apk`。

### 3. 装到手机

下载 artifact 的 zip，解压出 `app-debug.apk`，传到手机点安装。
需要允许「安装未知来源应用」。

### 如果构建失败

把 Actions 里失败那一步的日志（红色那几行）贴给我，我改。

**关于本机能验证到什么程度**（这条很重要，决定了要不要反复推）：

| 检查 | 本机能做吗 | 说明 |
|---|---|---|
| Java 语法、括号/语句结构 | ✅ 能 | 用本机 JDK 8 的 `javac` 直接编，零环境改动 |
| 自己类之间的方法/字段引用是否对得上 | ✅ 能 | 脚本逐个比对调用点与声明 |
| `org.json` 的类型与受检异常 | ✅ 能 | 用 `.stubcheck/` 里按 Android 签名写的桩（classpath 方式）验证 |
| **Android 平台 API 是否存在、签名是否对** | ❌ **不能** | 没有 android.jar。例如 `JSONArray.length`（漏括号）、`JSONObject.keySet`（安卓没有）这两个真实错误，本机查不出，只能靠 CI |

所以：**纯逻辑错误我可以本机清干净，Android API 用法错误只能等 CI 报。** 一次构建约 15 秒，比对着一份一份猜要快。

## 手机上还要手动做的三件事

权限给不足，服务会被系统掐掉。这些**没有 API 能替你点**：

1. **允许自启动**（小米：设置→应用→SpyWE→自启动；OPPO/vivo/华为各有类似开关）
2. **电池优化白名单**（App 首次启动会弹框引导，选「允许」）
3. **最近任务里锁定**（多任务界面下拉或长按图标锁定，防一键清理）

做完这三步，通知栏那条常驻通知只要还在，就说明在跑。

## 目录结构

```
android/
├─ settings.gradle
├─ build.gradle
├─ gradle.properties
└─ app/
   ├─ build.gradle
   └─ src/main/
      ├─ AndroidManifest.xml
      ├─ assets/public/        ← 原 Web 面板，未改动
      └─ java/io/qvx7n/meter/
         ├─ Core.java          全局状态持有者
         ├─ LocalServer.java   127.0.0.1 迷你 HTTP + /api 骨架
         ├─ MonitorService.java 前台服务
         ├─ MainActivity.java  WebView 容器
         └─ BootReceiver.java  开机自启
```