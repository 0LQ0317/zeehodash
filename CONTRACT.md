# ZeehoDash — 模块契约（所有子模块必须严格按此实现）

项目：Android 原生 Kotlin 应用，零第三方依赖（只用 Android SDK + org.json + kotlin stdlib）。
包名：`com.iris.zeehodash`
源码根目录：`/workspace/zeehodash/app/src/main/java/com/iris/zeehodash/`
minSdk 26，compileSdk 35，targetSdk 35。

目标：手机连上极核 AE4 SE+ 升级版（5 寸 TFT，800×480，C-LinkOS 2.0）的仪表 Wi-Fi，
通过亿连 EasyConn / PXC 协议把自绘的仪表盘 H.264 推流到仪表屏幕，并接收车把按键事件。

协议参考实现（只读，Swift，AGPL，允许参考协议事实，不可整段照抄）：
- `/workspace/carwithin/.../App/TailingConnection.swift`（会话、控制/辅助通道处理）
- `/workspace/carwithin/.../App/TailingProtocol.swift`（帧格式）
- `/workspace/carwithin/.../App/TailingIdentity.swift`（RSA 身份）
- `/workspace/carwithin/.../App/ZeehoOutput.swift`（编码与推帧循环）
- `/workspace/carwithin/.../App/ZeehoInput.swift`（按键解析）
- `/workspace/carwithin/.../App/TailingSocket.swift`（TCP 细节）
（路径中 `...` 是解压目录 `carwithin/CarWithin-main` 之类的实际目录，用 glob 找一下。）

## 协议事实（已从 CarWithin 源码确认）

- 端口（手机监听，仪表回连）：控制 `10922`、辅助 `10711`、视频 `10710`；仪表公告/探测端口 `10930`（手机主动连接）。
- 发现：手机连上仪表热点后，在本地 /24 子网里 TCP 连接候选 IP 的 `10930`（超时 0.4s，并发 16）。
- 探测握手：手机向 `仪表:10930` 发控制帧 `0x70000010`，payload 为 JSON
  `{"phoneType":"Android","packageName":"com.iris.zeehodash"}`；仪表回 `0x70000011`，payload JSON 含 `"status":true`。
  然后手机关闭这条 socket，仪表会反向连接手机的 10922 / 10711 / 10710。
- 控制帧：16 字节头，小端：`u32 command | u32 size(=16+payloadLen) | u32 (command XOR size) | u32 identifier`，后跟 payload。
  回复帧：`command+1`，`identifier` 原样回显，payload 见下。
- 辅助帧：8 字节头，小端：`u16 command | u16 payloadLen(<=8192) | u32 token`，后跟 payload。
  token 在回复中原样回显。
- 媒体流：视频 socket 上，仪表先发一个辅助帧 `0x72`（空 payload），手机回一帧裸 H.264 Annex B：
  第一帧 = 8 字节 0x00 + LE u32 长度 + 访问单元；之后 = LE u32 长度 + 访问单元。
  仪表每拉一次发一个 0x72，手机回一帧。

### 控制通道（10922）收到的命令与回复

- `0x10010`：payload JSON 含 `HUName`（非空字符串，<=128 字节）和 `HUID`（非空字符串）。
  手机生成 RSA-2048 密钥对（首次生成后持久化），对 `HUID` 的 UTF-8 字节做 **PKCS#1 v1.5 type 1 原始填充签名**
  （不是摘要签名；Java 用 `Signature.getInstance("NONEwithRSA")`，失败回退 `Cipher.getInstance("RSA/ECB/PKCS1Padding")` ENCRYPT_MODE + 私钥）。
  回复 `0x10011`（同 identifier），payload JSON：
  ```
  pxcVersion: "1.0.2"
  phoneUUID: <UUID 字符串，持久化>
  phoneBrand: Build.MANUFACTURER
  phoneModel: Build.MODEL
  phoneOsVersion: Build.VERSION.RELEASE
  phoneOs: "Android"
  package: context.packageName
  versionCode: <long>
  token: 0
  pubkey: <RSA 公钥 X.509 SubjectPublicKeyInfo DER 的 Base64（NO_WRAP）>
  encryptedHUID: <签名字节的 Base64（NO_WRAP）>
  bluetoothName: ""
  supportH264IFrame: true
  supportFunction: 128
  mirrorRequestReconnect: true
  ```
  记住 huid 与签名，供辅助通道校验。
- `0x10450`：回 JSON `{"time":<epochMs>,"currentTime":<epochMs+时区偏移ms>,"currentTimeZone":"Asia/Shanghai"}`（时区用系统默认）。
- `0x10350`：仪表发车把按键，payload 可能是 JSON `{"code":4357,"type":2}` 或二进制小端 u16×2。
  解析后回调 `listener.onKey(code, type)`；回复 `0x10351` 同 identifier 空 payload。
  按键码：LEFT 0x1103 / RIGHT 0x1104 / UP 0x1105 / DOWN 0x1106 / ENTER(确认) 0x1107 / HOME 0x2010 / BACK 0x2012 / MODE 0x1070。
  事件类型：0=抬起,1=按下,2=单击,3=双击,4=长按。
- `0x20000`：回复 `0x20001` 空 payload；然后（只做一次）按顺序发送：
  - `0x204c0` id=1 JSON `{"state":0,"msg":""}`
  - `0x20020` id=2 JSON `{"displayRotation":0,"width":min(w,h),"height":max(w,h),"enableAccessibility":false,"enableAOAHid":false,"mode":2}`（手机屏幕像素 w/h）
  - `0x20030` id=3 JSON 同上但 `mode:1` 且 `displayRotation:0`、`width:w,height:h`
  - `0x20050` id=4 空 payload
  - `0x205a0` id=5 JSON `{"isMaskVisible":false}`
  - `0x20590` id=6 JSON `{"control":1}`
  - 启心跳线程：每 2 秒发 `0x70000000`，identifier 从 7 起每 2 秒 +1。
- `0x103e0`、`0x10690`、`0x10780`、`0x103b0`、`0x103a0`、`0x10470`、`0x104a0`、`0x10020`、`0x10000`、`0x10040`、`0x10740`、`0x70000000`：
  一律回复 `command+1`、同 identifier、空 payload（这些是确认/通知）。
- `0x20021`、`0x20031`、`0x204c1`、`0x20491`、`0x20051`、`0x20591`、`0x205a1`、`0x70000001`、`0x80000010`：不回复。
- 默认未知命令：只记日志，不回复，不断开连接。

### 辅助通道（10711）

- `0x10`：payload 至少 32 字节；前 4 字节是小端 `u16 width, u16 height`；从偏移 32 开始是
  Base64（ASCII，尾部可能有 NUL）的签名回显。校验等于本机保存的签名且 `identity.verify(sig, huid)` 通过。
  校验尺寸：宽高为偶数、横屏（w>=h）、2..1920 / 2..1080。
  记下尺寸，回 `0x11`（同 token），payload = LE u32(2 表示 H.264) + LE u16 width + LE u16 height。
- `0x70`：回 `0x71`（同 token，空 payload），标记 mediaStarted。
- `0x40`：回 `0x41`（同 token，空）。
- `0x30`：回 `0x31`（同 token），payload = LE u32(5002) + LE u32(1)。
- `0x60`：回 `0x61`（同 token），payload = JSON `{"supportFunction":0}`。
- `0x20`：仪表屏触摸事件，无回复；解析后回调 `listener.onTouch(...)`。
  已知格式：从偏移 0 或 8 起 `u16 type, u16 x, u16 y, u16 slot`（type=1 按下/0 抬起之类，宽松解析）。
- 其他：回 `0x7f02`（同 token，空 payload）。

### 视频通道（10710）

仪表回连后 accept 得到 video socket。循环：读辅助帧，必须 `command == 0x72` 且 payload 空；
调 `frameProvider.produce(width, height)` 拿一帧 Annex B H.264 访问单元（可为 null 时最多重试等待 1 秒），
按上面的包格式写出。写失败/断线 → 会话失败退出。

## 模块 API 契约（必须逐字匹配）

### 1. `PxcProtocol.kt`

```kotlin
package com.iris.zeehodash

object PxcProtocol {
    const val PORT_CONTROL = 10922
    const val PORT_AUX = 10711
    const val PORT_VIDEO = 10710
    const val PORT_ANNOUNCE = 10930

    data class Control(val command: Int, val identifier: Int, val payload: ByteArray)
    data class Aux(val command: Int, val token: Int, val payload: ByteArray)
    data class KeyEvent(val code: Int, val type: Int)
    data class TouchEvent(val x: Int, val y: Int, val slot: Int, val down: Boolean)

    fun controlFrame(command: Int, identifier: Int = 0, payload: ByteArray = ByteArray(0)): ByteArray
    fun readControl(input: DataInputStream): Control
    fun auxFrame(command: Int, token: Int = 0, payload: ByteArray = ByteArray(0)): ByteArray
    fun readAux(input: DataInputStream): Aux
    fun mediaConfig(width: Int, height: Int, h264: Boolean = true): ByteArray
    fun parseJson(payload: ByteArray): org.json.JSONObject   // 去掉尾部 NUL 再解析
    fun parseKeyEvent(payload: ByteArray): KeyEvent?          // JSON 或 LE u16×2；code<0 返回 null
    fun parseTouch(payload: ByteArray): TouchEvent?           // 宽松解析
    fun leU16(data: ByteArray, offset: Int): Int
    fun leU32(data: ByteArray, offset: Int): Int
}
```

### 2. `PxcIdentity.kt`

```kotlin
package com.iris.zeehodash

class PxcIdentity(context: android.content.Context) {
    val phoneId: String          // 持久化的 UUID 字符串
    val publicKeyBase64: String  // X.509 SPKI DER 的 Base64（NO_WRAP）
    fun sign(huid: String): ByteArray      // 原始 HUID UTF-8 的 PKCS#1 v1.5 type 1 签名
    fun verify(signature: ByteArray, huid: String): Boolean
}
```
用 SharedPreferences 持久化（RSA-2048，私钥 PKCS#8、公钥 X.509、phoneId）。
构造时若已存在则加载，否则生成并保存。线程安全。

### 3. `PxcClient.kt`

```kotlin
package com.iris.zeehodash

interface PxcListener {
    fun onLog(line: String)
    fun onStatus(status: String)
    fun onReady(width: Int, height: Int)
    fun onKey(code: Int, type: Int)
    fun onTouch(x: Int, y: Int, slot: Int, down: Boolean)
    fun onStopped(error: String?)
}

fun interface FrameProvider {
    /** 返回 Annex B H.264 访问单元（带 00 00 00 01 起始码）；失败返回 null */
    fun produce(width: Int, height: Int): ByteArray?
}

class PxcClient(
    private val context: android.content.Context,
    private val targetIpInput: String,   // 空串 = 自动发现（扫描本地 /24 的 10930）
    private val listener: PxcListener
) {
    @Volatile var frameProvider: FrameProvider? = null
    fun start()   // 非阻塞：起后台线程完成 发现→监听→探测→握手→推流，全程回调 listener
    fun stop()    // 关闭所有 socket/线程，回调 onStopped(null)
}
```
要求：
- 所有网络 IO 都在后台 Thread，不阻塞调用线程。
- 自动发现：枚举本机非回环 IPv4 网卡与子网（NetworkInterface.interfaceAddresses.networkPrefixLength），
  候选顺序：上次成功 IP（SharedPreferences 存 "last_ip"）→ 网关 .1 → 本机同网段其他 IP；并发 16、超时 0.4s 连 10930。
  找到后复用该 socket 发探测帧。
- 监听 10922/10711/10710 用 `ServerSocket`（reuseAddress），accept 后校验 remote address == 仪表 IP（不匹配就关掉）。
- 控制/辅助/视频各一个处理线程；写 socket 加锁；任何 IO 异常 → 全部关闭并 `onStopped(err)`（仅一次）。
- 等待 media 尺寸（辅助 0x10）和 mediaStarted（辅助 0x70）都就绪且 video socket 已连接 → 调一次 `onReady(w,h)`。
- 心跳线程在收到控制 `0x20000` 后启动，每 2 秒一次 `0x70000000`，identifier 从 7 递增。
- 日志简洁一行一条，通过 `listener.onLog` 发出（如 "TCP 10922 已回连"、"仪表 HUID=..." 不要打印太长）。
- `stop()` 可重复调用；关闭后线程自行退出。

### 4. `H264Encoder.kt`

```kotlin
package com.iris.zeehodash

class H264Encoder(val width: Int, val height: Int, fps: Int = 30, bitRate: Int = 0) : AutoCloseable {
    fun encode(bitmap: android.graphics.Bitmap): ByteArray?  // Annex B 访问单元；关键帧前自动补 SPS/PPS
    override fun close()
}
```
要求：
- 默认码率：`min(12_000_000, max(2_500_000, 2_500_000 * width * height / (800*480)))`。
- MediaCodec `video/avc`，Baseline，I 帧间隔 1 秒，无 B 帧；ByteBuffer 输入模式优先
  （按 codec 支持选 COLOR_FormatYUV420SemiPlanar(21) / Planar(19) / YV12(20)），
  若只能用 Flexible(0x7F420888) 则用 `getInputImage` 按 Image plane stride 写入。
- 自己把 Bitmap ARGB 转 YUV420（BT.601 limited range）；不要依赖 AndroidX 或第三方库。
- 输出：收集 `BUFFER_FLAG_CODEC_CONFIG` 作为 SPS/PPS；对每个输出帧规范为 Annex B
  （已是起始码就保留；若是 AVCC 4 字节长度前缀则转成 Annex B）；
  若关键帧且缺 SPS/PPS（不含 0x67/0x68 NAL）就把参数集前置。释放所有输出 buffer。
- 线程安全：encode 只在推流线程串行调用。close() 释放 codec。

### 5. `DashState.kt` + `DashboardRenderer.kt`

```kotlin
package com.iris.zeehodash

class DashState {
    enum class Page { MAIN, SETTINGS }
    enum class Ambient { TRACK, BLAZE_RED, MINT_BLUE, AURORA_GREEN, OFF }
    enum class PowerUnit { AUTO, WATT, KILOWATT }

    var page: Page = Page.MAIN
    var settingsRow: Int = 0
    var brightness: Int = 100                 // 25/40/60/80/100
    var ambient: Ambient = Ambient.TRACK
    var powerUnit: PowerUnit = PowerUnit.AUTO
    var nitroEnabled: Boolean = true
    var nitroDelay: Float = 0.0f              // 0.0/0.5/1.0/1.5/2.0

    var speedKmh: Float = 0f
    var powerKw: Float = 0f
    var gear: String = "X1"
    var batteryPercent: Int = 49
    var rangeKm: Int = 100
    var tripKm: Float = 0f
    var rideMinutes: Int = 4
    var totalKm: Float = 24.1f
    var frontBar: String = "--"
    var rearBar: String = "--"
    var ambientTempC: Int = 20
    var modeLabel: String = "赛道"
    var timeText: String = "20:48"
    var readOnlyDemo: Boolean = true   // 演示数据标记（不影响绘制结构）

    fun handleKey(code: Int, type: Int)   // 仅 type==2(单击) 或 4(长按) 时生效；见下方按键逻辑
    fun tick(nowMs: Long, gpsSpeedKmh: Float?)  // 更新时间文本；gpsSpeedKmh==null 时用演示速度
}

class DashboardRenderer {
    fun draw(canvas: android.graphics.Canvas, width: Int, height: Int, state: DashState)
}
```
绘制要求（800×480 为基准，按 w/h 等比适配，支持 800×480 与 1600×770 等）：
- 纯黑底。主界面（复刻「米系」九号固件截图）：
  - 顶栏：左 电量图标+百分比、续航 km；中部 近光灯图标、TCS、ABS、绿色 READY、信号条；右 温度℃、时间；
    下面一条 1px 灰分隔线。
  - 左右两侧各一条红色竖向渐变窄条（贴边）。
  - 中央：超大白色车速数字（约 h*0.30 字号，粗体）、下方小号 "km/h"；
    左右对称两条弧形刻度（圆弧约半径 h*0.62，左右各跨 70°），刻度按 0..50 km/h 映射，
    40 以上红色，画主刻度线 + 数字（0/10/20/30/40/50），当前速度处画一个短粗指示线。
  - 左侧列：单次里程（如 "0.0 km"）+ 小字 "单次里程"；下方骑行时长 "0h 4min" + 小字 "骑行时长"。
  - 右侧列：小字 "瞬时功率" + 数值（按 powerUnit 格式化：AUTO 时 |kW|<10 显示 "x.x kW"，否则整瓦 "x W"；
    WATT 始终整瓦；KILOWATT 始终 "x.x kW"）；下方圆形档位徽章（描边圆 + 档位文字 + 小字 "档位"）。
  - 底部：分隔线，总里程（"24.1 km"）+ 小字；前胎压；中间三个小图标（导航三角/音乐音符/九宫格应用）；
    后胎压；右侧骑行模式（"赛道"）。
  - 底部中央氛围光：从底边中心向上扩散的径向渐变，颜色随 ambient 变化（TRACK 橙、BLAZE_RED 红、
    MINT_BLUE 青、AURORA_GREEN 绿、OFF 无），画在内容下层。
- 设置页（复刻截图）：左侧竖排页签「设置 / 车辆控制 / 连接手机 / 设备信息 / 仪表设置」（仪表设置 高亮蓝色 + 下划线），
  右侧设置行（白/灰文字 + 圆角胶囊按钮，选中蓝底白字，未选深灰底）：
  - 亮度：25% / 40% / 60% / 80% / 100%（当前值高亮）
  - 底部氛围背光：赛道模式 / 炽焰红 / 薄荷蓝 / 极光绿 / 关闭
  - 功率显示单位：自动(<10kW) / 始终瓦特(W) / 始终千瓦(kW)
  - 氮气加速特效：开启 / 关闭
  - 氮气进入延时：0.0秒 / 0.5秒 / 1.0秒 / 1.5秒 / 2.0秒
  当前行画一条细亮边框/左侧蓝色标记表示焦点。
- 亮度：全部绘制完成后按 (100 - brightness) 盖一层黑色半透明蒙版（alpha = (100-brightness)*2.2）。
- 按键逻辑 `state.handleKey(code, type)`：
  - type 不是 2（单击）或 4（长按）直接忽略。
  - 主界面：UP(0x1105) 单击 → 进设置页（settingsRow=0）；MODE(0x1070) 单击 → 切换 MAIN/SETTINGS。
  - 设置页：UP/DOWN 移动行（0..4 循环）；LEFT/RIGHT 改当前行选项（循环）；
    ENTER(0x1107) 单击 → 当前行选项前进一档；HOME(0x2010) 单击或长按 ENTER → 回主界面。
  - 不处理 BACK(0x2012)（整车上是倒车挡）。
- `tick()`：更新 `timeText` 为系统时间 HH:mm；更新 rideMinutes/tripKm（演示时缓慢累加）；
  gpsSpeedKmh 非 null 则用之，否则演示速度在 0..38 之间平滑波动（用时间做正弦）；powerKw 按速度
  与氮气设置演示（0..4.5 kW 左右并合理回落）。

### 6. `MainActivity.kt`（主线写，不派发）

界面：IP 输入框、开始/停止按钮、模拟开关、状态文本、日志、仪表预览 View。
权限：INTERNET + ACCESS_NETWORK_STATE + ACCESS_WIFI_STATE；定位权限可选（GPS 速度）。
推流线程：`FrameProvider.produce` 内：renderer.draw 到 Bitmap → encoder.encode → 返回。
