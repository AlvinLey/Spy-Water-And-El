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

## 第 2 步：功能落地

面板现在有真实数据了。两块表每张卡片：

- 余额 / 剩余量 / 单价
- **日消耗**：近 24 小时「可测区间」的用量速率 × 24，单位是 kWh / m³（不是钱）。
  数据不足以算出速率时显示「—」。窗口内有未补录的充值断点会带 `*`，表示实际更大。
- **预计可用**：余额 ÷（用量速率 × 单价 × 24）

新增**近两周每日用量**柱状图（在折线图下方）：

- 每块表一行图，**14 根柱子**，横轴从左到右是 14 天前 → 今天
- 柱高 = 当天所有**可测区间**的用量之和，单位 kWh / m³
- 灰色**细线**（不是柱子）= 那天没有可测数据，用来区别于「那天用了 0」
- **斜纹柱** + 数值带 `*` = 那天有未补录的充值断点，实际用量比柱子高
- 图下三个指标：近 14 天合计 / 有数据天数 / 日均

充值那天的处理方式是关键：

- **补录了金额** → 用 `消耗 = 上次余量 + 充入余量 − 本次余量` 反推出该段用量，计入当天柱子
- **没补录** → 那一段测不出来，画成斜纹柱并标 `*`，不让它看起来像"那天用得少"

> 这两张图只在 App 里出现。PC 版 `server.js` 不返回 `daily` 字段，面板会自动隐藏这一块
> 并退回旧的「日消耗=金额」口径——已实测不会白屏。

### 历史数据保留窗口

**只存近两周**（`Config.RETENTION_DAYS = 14`）。每次采集入库后按时间裁剪：

```java
long keepFrom = System.currentTimeMillis() - Config.RETENTION_DAYS * 24L * 3600 * 1000;
while (list.length() > 0 && list.getJSONObject(0).optLong("ts", 0) < keepFrom) list.remove(0);
```

`HISTORY_LIMIT = 3000` 仍保留，作为条数兜底（防止短时间内刷出巨量数据）。
所以 `readings.json` 不会无限增长，手机存储占用稳定在几百 KB 级。

### 充值提醒（多档位）

按你的定义，电看**电量**、水看**金额**：

| 表 | 依据 | 提醒档位 |
|---|---|---|
| 电费 | 剩余电量（`qty`） | 10 度 / 5 度 / 3 度 / 1 度 |
| 水费 | 剩余金额（`amount`） | 10 元 / 5 元 / 3 元 / 1 元 |

档位写在 `Config.meters()` 里，每块表三个字段：

```java
m.put("alertMetric", "qty");          // qty = 剩余量，amount = 剩余金额
m.put("alertUnit", "度");             // 通知里显示的单位
m.put("alertLevels", [10, 5, 3, 1]);  // 从高到低
```

判定规则抽成了纯函数 `AlertRule`（不依赖 Android），因此**本机就能跑测试**：

| 规则 | 说明 |
|---|---|
| 跌破 | 当前值 **≤** 档位即算跌破（恰好等于也算） |
| 取最深一档 | 满足条件的档位里取**最小**的那个 |
| 只提醒一次 | 同档位内继续下降不重复提醒 |
| 暴跌合并 | 12 → 0.4 只发一条「已到 1 度」，不会 10/5/3/1 连炸四条 |
| 回升重置 | 充值后数值回到最高档之上，记录清空，下次可重新逐档提醒 |
| 落盘 | 已提醒档位存 `files/data/alertState.json`，重启不重炸 |

通知文案示例：

```
电费需要充值
剩余电量 4.8 度，已到 5.0 度 提醒线，建议尽快充值

水费需要充值
剩余余额 2.9 元，已到 3.0 元 提醒线，建议尽快充值
```

跑测试（本机 JDK 8，不需要 Android）：

```powershell
# 编译 AlertRule + 测试类，用 java 直接跑
# 测试文件：.tools\AlertRuleTest.java（不进仓库）
```

覆盖 9 个用例：逐档下降、暴跌合并、同档不重复、充值重置、边界（=10 算跌破 / 10.0001 不算）、
水费同一套、NaN 与负值、空档位、档位乱序。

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

**装过一次之后，以后每次拿到新 apk 都是「直接覆盖安装」，不用卸载，历史数据全在。**

## 为什么能直接覆盖（签名已固定）

Android 判断"能不能覆盖安装"只看两件事：**包名相同** + **签名相同**。

- 包名 `io.qvx7n.meter` 固定不变 ✅
- 签名：默认的 debug 签名用的是 `$HOME/.android/debug.keystore`，而 GitHub Actions
  **每个 job 都是全新 VM，会随机生成一份新密钥**。签名一变，新包就装不上去
  （`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），只能卸载重装，而**卸载会清掉应用数据**。

所以项目里固化了一把签名密钥 `android/app/spywe.keystore`（别名 `spywe`，口令 `spywe2026`），
debug / release 都用它签：

```gradle
signingConfigs {
    spywe {
        storeFile file('spywe.keystore')
        storePassword 'spywe2026'
        keyAlias 'spywe'
        keyPassword 'spywe2026'
    }
}
buildTypes {
    debug   { signingConfig signingConfigs.spywe }
    release { signingConfig signingConfigs.spywe }
}
```

证书指纹（应始终是这个）：

```
SHA256: 06:38:6D:DD:68:4A:8F:F8:A9:85:BA:7E:64:34:92:DF:7D:54:8F:93:BC:CB:94:CE:65:1A:C9:C2:CA:BC:49:1B
```

CI 每次构建都会把 APK 的实际签名指纹打印在日志里（`Show signing certificate fingerprint`），
可以对着看是否一致。

> **⚠️ 一次性注意**：你现在手机上装的那个包，是用「随机 debug key」签的，和这把新密钥不同，
> 所以**这一次**必须先卸载再装（那个版本还没有抓取功能，data 目录是空的，不会丢东西）。
> 从这之后所有版本都能直接覆盖。

> **安全提醒**：keystore 在仓库里，等于谁拿到仓库就能签出你手机愿意接受的更新包。
> 所以仓库必须保持**私有**。要更严格可以把 keystore 从仓库移除、改存 GitHub Secrets
> （base64 存 secret，workflow 里解码成文件，口令也读 secret）。需要的话我改。

## 数据存在哪、什么情况下会丢

数据写在 `Context.getFilesDir()/data/`：

```
/data/data/io.qvx7n.meter/files/data/readings.json    历史读数
/data/data/io.qvx7n.meter/files/data/settings.json    自动查询开关
/data/data/io.qvx7n.meter/files/data/schedule.json    手工改过的时刻表（改过才有）
/data/data/io.qvx7n.meter/files/data/recharges.json   补录的充值记录
```

| 操作 | 数据 |
|---|---|
| 覆盖安装新 apk（签名一致） | **保留** ✅ |
| 手动「清除数据」/ 卸载 | 删除 ❌ |
| 改 `applicationId` | 等于换了个 App，数据不跟过来 ❌ |
| 换手机 / 恢复出厂 | 删除（`allowBackup=false`，不做系统备份） |

所以：**永远不要改 `applicationId`**。`versionCode` 由 CI 的 run number 自动递增，
不会出现"版本号回退导致装不上"。

### 如果构建失败

把 Actions 里失败那一步的日志（红色那几行）贴给我，我改。

### 本机自检：`android\check.bat`

本机没有装 Android SDK，但已经下载了**真正的 `android.jar`（API 34）** 放在 `.tools/`（不进仓库）。
`check.bat` 用它做**与 CI 同等严格的真实编译**：

```cmd
cd /d "D:\Spy Syetem\android"
check.bat            :: 退出码 0 = 编译通过
```

它强制校验的东西和 CI 完全一致：

- Android API 是否存在（例如 `JSONObject.keySet()` 在安卓就没有）
- 方法签名是否正确（例如 `JSONArray.length` 是方法不是属性）
- **受检异常是否都被捕获**（例如 `getBoolean()` 抛 `JSONException`）

> 这比自己手写 `org.json` 桩可靠得多。之前用桩时，我在桩里误加了安卓不存在的 `keySet()`，
> 结果本机报「通过」而 CI 报错——桩永远只能验证它自己写了什么。
>
> `.tools/android.jar` 若被清理，重新获取方式：下载
> `https://dl.google.com/android/repository/platform-34-ext7_r03.zip`（60MB）解压，
> 把 `android-34/android.jar` 放到 `.tools/platform-34/android-34/`。

**仍然验不到的**：资源编译（`aapt2`）、清单合并、签名。这三项需要 build-tools，只有 CI 能做。
好消息是最新一轮 CI 已经跑过了 `processDebugResources` 和 `validateSigningDebug`（资源与图标都有效），
失败只停在 Java 编译。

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