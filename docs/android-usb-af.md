# Android USB 外接识别接入

## 实现路径

`MainActivity` 通过 `UsbAfViewModel` 处理 USB 授权。用户从界面启动后，`UsbAfService` 以前台服务运行，负责取帧、推理和回传。手机锁屏或切到其他 App 后，服务继续运行，暂停生成手机预览。服务在识别期间用部分唤醒锁保持 CPU 运行。

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as ZBridge
    participant M as 手机识鸟模型
    participant C as Z 7II 外接 AF 模块
    U->>C: 选择 AF-S/C 与外接宽区域/自动区域
    U->>A: OTG 连接，开始 USB 识别并授权
    A->>C: OpenSession(1)
    C-->>A: PTP OK
    A->>C: 0x94E0，无参数
    C-->>A: 帧元数据、ROI、灰度图 + OK
    loop 服务运行，单笔事务串行
        A->>M: 整帧灰度图与 ROI
        M-->>A: 区域内鸟眼、鸟头、鸟身框，或漏检
        A->>C: 0x94E0，上一帧 tick 与结果
        C-->>A: 上一结果状态、新帧或空帧 + OK
        C->>C: 校验时效、模式、ROI；出框并交付原厂 AF
    end
    U->>A: 停止识别
    A->>C: 当前事务结束后 CloseSession
    A->>A: 释放接口与 USB 设备
```

## 文件分工

| 文件 | 职责 |
| --- | --- |
| `UsbAfProtocol.kt` | PTP 容器编码与重组、事务号验证、v1/v2 帧解析、Q16 回传 |
| `UsbCameraTransport.kt` | 查找 PTP 接口和 Bulk 端点、16 KiB 分段读写、接口释放 |
| `UsbAfViewModel.kt` | USB 授权、界面开始与停止入口 |
| `UsbAfService.kt` | USB 会话、识别循环、预览、断连处理和通知 |
| `BirdDetector.kt` | 灰度缩放、LiteRT GPU／CPU 推理、区域内候选选择和 Q16 坐标映射 |
| `assets/bird_body.tflite` | 192×128 全局鸟身检测模型 |
| `assets/bird_parts.tflite` | 128×128 局部鸟眼／鸟头检测模型 |
| `cpp/bird_jni.c`、`bird_inference.h`、`bird_model.inc`、`bird_weights.bin` | FastestDet 定点回退实现 |
| `UsbAfCard.kt` | 开始/停止入口、灰度预览、区域和检测框、AF-S/C 状态 |
| `usb_devices.xml` | Z 7II USB VID/PID 设备过滤 |

`0x94E0` 的字节格式以 [USB 协议文档](usb-af-protocol.md) 为准。新帧只在完整 PTP Data 和 Response 都校验后才交给模型。每轮最多保留一个结果，无帧时零参数轮询；明确漏检发送 tick 单参数。过期、忙和框外拒绝由后续帧恢复，PTP 失步或超时结束连接。

OpenSession 的 `0x201E` 表示已有会话，ZBridge 在取得接口后复用它，以事务号 1 继续取帧。C 1.70 不在此响应中附 SessionID，客户端同时兼容有／无该参数；其它操作的 `201E` 仍报错。失败信息带操作码与响应码，以区分开会话、取帧和关会话失败。

USB 授权回调使用预先绑定的请求标识，对应设备名称和 ID 保存在待授权请求中。回调不依赖系统填入 `EXTRA_DEVICE` 或 `EXTRA_PERMISSION_GRANTED`，而是重新枚举对应设备并查询 `UsbManager.hasPermission()`。保持不可变 PendingIntent，每次申请取消同设备旧 PendingIntent，避免重试时复用旧回调；用户取消后，迟到回调不能重新启动识别。

系统授权弹窗使 Activity 暂停／停止时保留待授权请求，回到前台后再次核对权限。等待授权期间也定期核对真实授权状态，避免手机漏发回调后一直停在等待界面。只在 App 前台启动识别，用户拒绝、取消或拔线时结束请求。单元测试覆盖以上授权状态转换；手机授权与回调的完整实机结果仍待核验。

手机界面的黄框表示本地识别结果，不代表相机已经合焦。AF-S/C、区域位置和 C1/C2 尺寸仍由相机设置。识别模型、USB 通讯及预览均不依赖网络。

USB 会话使用固定工作线程创建、调用和释放两级模型的 GPU Delegate。模型后端和切换记录可从 `adb logcat -s ZBridgeBird:I tflite:I` 查看。检测器从 384×256 源帧裁出鸟身区域，按鸟眼、鸟头、鸟身的顺序选取活动区域内的对焦点。

## 验证

运行 `:app:testDebugUnitTest :app:assembleDebug`。新增协议测试覆盖两种对焦模式、区域字段、无帧、v1 兼容、高位 tick、错误长度和 ROI、USB 拆包、Data/Response 合包、PTP 错误及失步后关闭行为。原有 BLE 协议测试继续运行。APK 编入三个 ABI 的 JNI 库与模型许可证。

此前的鸟身版本已在手机和相机上验证息屏续跑和解锁后恢复预览。两级识别已在 Android 模拟器验证，相机实际合焦与手机 GPU 延迟待实机测量。

上机依次做 AF-S 自动、AF-S 宽区域、AF-C 自动、AF-C 宽区域四组。先用此前能识别的静止鸟图，观察 App 与相机框，再按 AF-ON；宽区域移出目标应停止交付，移回应恢复。验证息屏时，在手机锁屏后移开并重新对准鸟图，用相机上的识别框和 AF-ON 确认仍在识别新取景。解锁回到 ZBridge 应恢复实时预览。随后检查切换 App、停止、拔线和重连。蓝牙遥控可单独按原流程验证。

## 构建与模型来源

NDK 版本固定为 `28.0.12674087`，使用系统安装的 SDK 和 Gradle Wrapper。`generateBirdWeights` 在构建目录生成 C 权重 include，ndk-build 编译 `arm64-v8a`、`armeabi-v7a`、`x86_64`。无需手动复制手机动态库。

FastestDet 回退模型来自固件开发仓库的 `codex/usb-subject-af` 分支 `04919fa`，使用 256×256 等比例补边。JNI 的输入和坐标仍是相机原始 384×256。ARMv7 内核使用 C 除法。LiteRT 模型的训练和导出见 [模型训练](../training/README.md)。
