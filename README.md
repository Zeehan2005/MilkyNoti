# MilkyNoti

> <img width="480" height="480" alt="应用内通知查看" src="https://github.com/user-attachments/assets/d646806e-23dd-4ad7-b954-ceb9be123c81" />
>
> *应用内通知查看*
>
> <img width="480" height="480" alt="转发至手表系统通知中心效果（Android AOSP HyperOS）" src="https://github.com/user-attachments/assets/c2fbe010-68bf-42b9-9185-b12af5c107a6" />
>
> *转发至手表系统通知中心效果（Android AOSP HyperOS）*

把手表的通知栏变成手机通知中心的延伸。

MilkyNoti 通过低功耗蓝牙（BLE）把 Android 手机的通知镜像到独立 Android 手表，并允许在手表上清除通知、在手机上打开应用。整个链路端到端加密，不依赖 Google 移动服务，也不需要 Wear OS 的系统级通知桥接——适合没有 Wear OS 服务的手表或希望完全掌控数据链路的用户。

手机端是 GATT Server（广播并等待连接），手表端是 GATT Client（扫描并连接）。

## 功能

- **实时通知镜像**：手机收到通知后经加密通道推送到手表。
- **存量通知补发**：连接（含断线重连）建立会话后，把通知栏中已有通知静默同步到手表，避免积压通知集体震动。
- **完全跟随手机通知设置**：是否转发由系统 `NotificationListenerService.Ranking` 与通知渠道决定，与 Wear OS 系统桥接的排除规则一致（`localOnly`、`noClear`、普通 `ongoing` 等不转发；导航、通话、媒体等实时动态除外）。
- **提醒策略由通知渠道决定**：渠道关闭声音就不响铃，关闭震动就不震动；勿扰模式下来电与闹钟可穿透并持续提醒。
- **手机使用时手表静音**：通知到达时若手机正亮屏且已解锁，手表一律静音不震动（可在手表设置中开关，默认开启），通知仍会进入手表通知中心。
- **手表侧交互**：查看通知详情、左滑/点按清除并回传手机、调用手机端 `contentIntent` 打开应用、通过 `RemoteInput` 回复消息。
- **设备记忆与自动重连**：配对后记住手机地址与公钥，断线自动重连并恢复加密会话，无需每次核对指纹。
- **系统通知栏集成**：镜像通知直接发布到手表系统通知中心，按手机的「响铃/震动」组合进入对应渠道。
- **前台服务与开机自启**：双端均以 `connectedDevice` 前台服务常驻，重启后自动恢复。
- **测试通知**：手机端可发送一条测试通知，验证真实镜像链路。

## 架构

```mermaid
flowchart LR
    subgraph Phone["手机端 :phone"]
        A[NotificationListenerService] --> B[PolicyEngine]
        B --> C[BridgeBus 出站队列]
        C --> D[BridgeService 前台服务]
        D --> E[BlePeripheral GATT Server]
        E -->|BLE 加密帧| F[(GATT 服务)]
    end

    subgraph Watch["手表端 :wear"]
        F --> G[BleCentral GATT Client]
        G --> H[WearState 通知仓库]
        H --> I[MirroredNotifications 系统通知]
        H --> J[Wear Compose UI]
        J --> K[WearBus 动作队列]
        K --> G
    end

    E -.->|共享| P[":protocol"]
    G -.->|共享| P
```

| 模块 | 说明 |
| --- | --- |
| `:protocol` | 双端共享协议：CBOR 消息模型、分片帧编解码、ECDH/HKDF/AES-GCM 密码学、会话状态。 |
| `:phone` | 通知监听、转发策略、GATT Server、前台服务与 Material 3 管理界面。 |
| `:wear` | GATT Client、连接与握手、通知仓库、系统通知发布、Wear Compose 界面。 |

## BLE 服务

服务 UUID：`9a7b2c10-4d5e-4f60-8a21-3b7c9d0e1f42`

| 特征 | UUID 后缀 | 属性 | 用途 |
| --- | --- | --- | --- |
| `PAIR` | `0001` | Write / Notify | 配对握手：交换公钥、恢复会话 |
| `CTRL` | `0002` | Write / Notify | 控制消息：配对确认、会话恢复确认、ACK |
| `NOTIFY_OUT` | `0003` | Notify | 手机 → 手表：加密通知数据 |
| `ACTION_IN` | `0004` | Write | 手表 → 手机：加密动作帧（清除、回复、打开） |
| `DEVICE_INFO` | `0005` | Read | 设备标识（`NB-1.0`） |

- 连接后手表主动请求 MTU 517，实际分片按 `min(mtu, 517) - 5` 收敛。
- 数据帧头固定 9 字节：`msgId(4) + index(2) + count(2) + flags(1)`，其后是密文与 16 字节 GCM 标签。
- 同一条消息的所有分片共享 `msgId`，接收端按序重组并对已完成 `msgId` 去重。

## 安全设计

1. **配对**：双端各持有一条 P-256 身份密钥（应用私有存储）。手表发起 `PairOffer` 后，双方通过 ECDH 得到共享密钥，再用 HKDF-SHA256 派生 256 位会话密钥；密钥派生的 salt 按字节序规范化拼接双方公钥。
2. **人工核对**：手机界面显示手表公钥的 SHA-256 指纹（`AA:BB:...`），用户确认后会话才生效。已信任的指纹在后续连接中自动确认。
3. **会话恢复**：重连时手表发送 `SessionResume`，手机用已保存的对端公钥重新派生密钥并分配新的 `sessionId`，计数器从 0 重新开始，避免复用旧 nonce。
4. **传输加密**：每条帧使用 `AES-256-GCM`，nonce 由 `sessionId + 单调计数器` 组成，帧头作为 AAD 一并认证。
5. **防重放**：接收端维护单调递增的高水位计数器，重复或乱序旧帧直接丢弃；`FrameReassembler` 还会丢弃已完成的 `msgId`。

## 构建

### 环境要求

- JDK 17 及以上
- Android SDK Platform 37（`compileSdk = 37`、`compileSdkMinor = 2`，即 android-37.2）
- Gradle 9.9.x
- Android Gradle Plugin 9.5.3、Kotlin 2.4.21（由根 `build.gradle.kts` 声明）

在项目根目录创建 `local.properties` 并指向本机 SDK：

```properties
sdk.dir=C\:\\path\\to\\Android\\Sdk
```

> 仓库未提交 `gradlew` / `gradlew.bat` 脚本。可先执行 `gradle wrapper` 生成，或直接使用本机已安装的 Gradle 9.9.x。

### 编译

```powershell
gradle :phone:assembleDebug :wear:assembleDebug
```

产物会自动命名为版本化 APK：

- `phone/build/outputs/apk/debug/MilkyNoti-phone-v0.0.0.apk`
- `wear/build/outputs/apk/debug/MilkyNoti-wear-v0.0.0.apk`

版本号在根 `gradle.properties` 中统一维护，双端共用：

```properties
milky.versionName=0.0.0
milky.versionCode=1
```

## 安装与使用

### 手机端

1. 安装 `MilkyNoti-phone-*.apk` 并首次打开，授予蓝牙、通知等运行时权限。
2. 在系统「通知使用权」中开启 MilkyNoti（应用内提供跳转入口）。
3. **小米 / 红米用户必须额外开启「自启动权限」**，否则 MIUI 会在后台拒绝绑定通知监听服务，表现为权限已授予但收不到通知。
4. 保持前台服务运行，应用会周期性检查监听器绑定状态并自动重绑。

### 手表端

1. 安装 `MilkyNoti-wear-*.apk` 并授予蓝牙、通知权限。
2. 打开应用，自动扫描手机并建立 BLE 连接。
3. 手机端弹出配对请求时，核对两边显示的指纹并点击「确认配对」。
4. 手表显示「已加密连接」后，手机的新通知会出现在手表通知中心。

连接成功后可用手机端的「发送测试通知」验证整条链路。

手表端「设置」中可开关「手机使用时静音」：开启后，手机亮屏使用期间到达的通知只进通知中心、不震动；关闭后恢复按通知渠道提醒。

### 忘记设备

双端均提供「忘记已配对设备」：清除地址、公钥、信任指纹与当前会话，下次连接需要重新核对指纹。

## 通知转发规则

策略层完全追随手机系统设置，不维护应用白名单：

| 条件 | 行为 |
| --- | --- |
| 应用或渠道被用户关闭通知（`importance == NONE`） | 不转发 |
| 通知被系统暂停、`FLAG_LOCAL_ONLY`、`FLAG_NO_CLEAR` | 不转发 |
| `ongoing` 通知（导航、通话、媒体、进度类实时动态除外） | 不转发 |
| 勿扰模式未放行 | 静默，不响铃不震动 |
| 手机正亮屏且已解锁（开启「手机使用时静音」时） | 静默，不响铃不震动、不弹提醒 |
| 来电 / 闹钟 | 穿透勿扰，持续提醒直到用户停止 |

声音与震动严格来自通知渠道：渠道关闭声音时不补默认铃声，关闭震动时不补默认震动，两者都关闭时镜像通知保持静音。「手机使用时静音」在此基础上按通知到达时刻的手机状态（亮屏且解锁）整体静默，锁屏界面亮着不计为使用。

## 目录结构

```
MilkyNoti/
├── protocol/                 # 双端共享协议与密码学
│   └── src/main/java/.../protocol/
│       ├── BleUuids.kt       # GATT 服务与特征 UUID
│       ├── Messages.kt       # CBOR 消息模型
│       ├── FrameCodec.kt     # 分片帧编解码与重组
│       └── Crypto.kt         # ECDH / HKDF / AES-GCM / 会话状态
├── phone/                    # 手机端应用
│   └── src/main/java/.../phone/
│       ├── NotificationCaptureService.kt
│       ├── PhoneUsageMonitor.kt # 判断手机是否亮屏使用中
│       ├── PolicyEngine.kt
│       ├── BlePeripheral.kt  # GATT Server
│       ├── BridgeService.kt  # 前台服务
│       └── ui/               # Material 3 界面
├── wear/                     # 手表端应用
│   └── src/main/java/.../wear/
│       ├── BleCentral.kt     # GATT Client 与握手
│       ├── WearBridgeService.kt
│       ├── MirroredNotifications.kt
│       ├── AlertPlayer.kt
│       └── ui/               # Wear Compose 界面
├── reference/aosp/           # 通知栏与通知模板的 AOSP 参考布局
└── design/                   # 图标与设计稿
```

## 已知限制

- 协议中已定义 `Ack` / `Credit` 消息，但完整的应答重传与流控尚未启用。
- 通知列表保存在内存中，进程重启后依赖手机的存量同步恢复。
- 同一时间只支持一台已配对手表；尚未实现多设备管理与手表 Tile / Complication。
- 真机适配以 MIUI 手机 + Android 手表为主，其他 ROM 的省电策略可能需要额外白名单设置。


## 开发者的碎碎念

> 之所以做这个应用，是因为最初主播是使用 Apple Watch 的，AW和iPhone衔接的非常丝滑。因为各种原因后面没有用iPhone了，也就没有再用Apple Watch。最初是买的是RTOS手表，当然还是和全智能手表差很多啊，所以换了一台三星的手表，看中的就是 WearOS 的衔接。WearOS的衔接确实不错，但是因为本人不是三星手机，再加上三星手表的运动功能有点不符合国内的环境，又换掉了。主播手机用的小米，听说 Xiaomi Watch 5 国行是安卓内核，就买了，没想到这样一台目标为“腕上小手机”的手表应该是更加智能的，结果衔接差不多就是个手环（或许小米真的适合做手环？），通知只有单个应用开或不开，开就一定会响铃震动，这对用过 AW 和 WearOS 的主播简直是灾难。但毕竟是安卓内核，AI时代要啥自己搞，就有了这个应用。真心希望小米能好好地对标一下苹果和WearOS，看看人家的真智能手表怎么做，细节要怎么打磨，学清楚了这些细节其实放到手环上也仍然很能打。