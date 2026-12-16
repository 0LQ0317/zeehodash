# ZeehoDash

给 **极核 AE4 SE+ 升级版（5 寸 TFT 800×480，C-LinkOS 2.0）** 做的原生仪表盘投屏 App。
走原厂 MotoPlay 同一套 **亿连 EasyConn / PXC** 协议，把自绘的「米系 / SU7 风」仪表画面用 H.264 推到仪表屏幕，
并接收车把按键（上下左右 / 确认 / HOME）做菜单交互。不刷固件、不改车机文件。

## 结构

```
zeehodash/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/iris/zeehodash/
            ├── MainActivity.kt        # UI、权限、GPS、推流驱动
            ├── PxcClient.kt           # PXC 会话：发现/监听/握手/心跳/按键/媒体
            ├── PxcProtocol.kt         # 控制帧 & 辅助帧编解码、JSON/按键/触摸解析
            ├── PxcIdentity.kt         # RSA-2048 身份（PKCS#1 v1.5 type 1 原始签名）
            ├── H264Encoder.kt         # MediaCodec H.264 编码（Bitmap → Annex B）
            ├── DashState.kt           # 仪表状态、设置项、按键逻辑、演示数据
            └── DashboardRenderer.kt   # 800×480 Canvas 自绘仪表 + 设置页
```

## 协议要点

- 手机监听：`10922`（控制）、`10711`（辅助/媒体配置）、`10710`（视频拉帧）。
- 仪表探测：手机连仪表热点后，向 `仪表IP:10930` 发控制帧 `0x70000010`
  `{"phoneType":"Android","packageName":"com.iris.zeehodash"}`，仪表回 `0x70000011 {"status":true}` 后回连手机三个端口。
- 控制帧 16 字节小端头：`command | size | command^size | identifier`；回复 `command+1` 且回显 identifier。
- 辅助帧 8 字节小端头：`u16 command | u16 len | u32 token`。
- `0x10010` 握手：仪表给 `HUID`，手机用 RSA-2048 对 HUID 做 PKCS#1 type 1 原始签名，
  回 `pubkey`（X.509 SPKI Base64）与 `encryptedHUID`（签名 Base64）。
- 辅助 `0x10`：仪表回报尺寸 + 签名回显；手机回 `0x11` + `H.264(2) | w | h`。
- 辅助 `0x70` → `0x71` 开流；视频口每收到一次 `0x72` 就回一帧裸 H.264 Annex B
  （首帧多 8 字节 0x00 前缀）。
- 车把按键走控制 `0x10350`：`{"code":4357,"type":2}`；码表 UP 0x1105 / DOWN 0x1106 / LEFT 0x1103 /
  RIGHT 0x1104 / ENTER 0x1107 / HOME 0x2010 / MODE 0x1070。

## 构建

用 Android Studio（Ladybug 或更新）直接打开 `zeehodash/`，或命令行：

```bash
cd zeehodash
gradle :app:assembleDebug    # 需要 Android SDK 35 + JDK 17
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

## 使用

1. 手机连上仪表发出的 Wi-Fi 热点（先划掉官方「极核」App 后台，避免占用端口/连接）。
2. 安装并打开 ZeehoDash，IP 留空（自动扫子网 10930）或手填仪表 IP，点「开始投屏」。
3. 仪表进入投屏/MotoPlay 页面，等状态显示媒体协商完成后画面即上屏。
4. 车把方向/确认键可操作设置页：主界面按 UP 进设置，UP/DOWN 选行，LEFT/RIGHT 改选项，ENTER 确认，HOME 返回。

## 当前版本已知边界

- 车况数据（档位、功率、电量、胎压）在 PXC 投屏通道里没有随流下发，本版用演示数据 + 可选 GPS 速度；
  真要接实车数据，需要另外接车辆 BLE 遥测或解析控制通道其它命令，接口留在 `DashState`。
- 设置页只改本 App 的画面参数（亮度/氛围色/功率单位/氮气演示），不会写车机设置。
- 仪表在 `0x10` 协商里若上报 1600×770，会按该尺寸渲染编码；编码器走 Bare YUV（优先 NV12/I420），
  个别机型编码器挑格式时看界面日志。
- 车机固件层（cf_dash / cf_easyconnect 替换）不在本工程范围，那是下一步的固件包逆向。
