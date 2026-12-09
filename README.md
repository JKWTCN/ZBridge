# ZBridge

ZBridge 是面向 Nikon Z 7II 的 Android 相机工具，支持蓝牙遥控和 USB 外接识鸟。蓝牙提供扫描、配对、重连、半按对焦、快门、时间同步和单次定位同步。USB 通过 OTG 获取相机灰度取景，在手机本地识鸟并回传目标框。

## 使用

1. 在相机设置菜单进入「连接至智能设备 → 配对（蓝牙）→ 开始配对」。
2. 在 ZBridge 里点「扫描相机」，选中相机。同意 Android 蓝牙权限，再在手机和相机上核对并确认配对码。
3. 连接后可半按对焦、拍摄或同步时间。同步定位会请求手机定位权限，坐标经 BLE 写入相机。
4. 配对完成后，打开 ZBridge 或回到 App 时会自动连接已保存的相机，前台断线也会重试。手动断开后，可点「连接已配对相机」恢复连接，也可离开并重新打开 App。

照片传输、Wi-Fi 实时取景和后台连续定位待实现。机型兼容性以实机验证为准。

## USB 外接识别

1. 相机需使用 Z 7II C 1.70 的 `1.70-r4` 宿主和 `z7ii-extensions` v0.31.0 或更新的扩展模块。选择照片 **AF-S** 或 **AF-C**，在 i 菜单选择 **宽区域 AF（外接）** 或 **自动区域 AF（外接）**。USB 模式设为 **MTP/PTP**。
2. 通过支持数据传输的 OTG 线将相机接到手机。此功能不要求蓝牙配对。
3. 打开 ZBridge，点 **开始 USB 识别**，允许访问相机。手机显示 384×256 灰度画面，红框为宽区域，黄框为选中的鸟眼、鸟头或鸟身。自动区域搜索整幅画面，宽区域只选中心落在红框内的目标。
4. 对准静止鸟图先观察框，再按相机 AF-ON 检查 AF-S 合焦锁定或 AF-C 持续对焦。相机模式和区域由机身选择，手机界面读取并显示。
5. 开始识别后，可以锁屏或切到其他 App。保持 OTG 连接和相机取景，用机身 AF-ON 对焦。回到 ZBridge 点 **停止 USB 识别** 结束会话。系统允许 ZBridge 通知时，也可以从通知停止。拔线或出错后重新点击开始。

APK 内置灰度鸟身和鸟头／鸟眼模型。一级从整帧找鸟身，二级从灰度源帧裁剪鸟身附近的局部区域，按鸟眼、鸟头、鸟身的顺序选择对焦目标。兼容手机优先使用 LiteRT GPU Delegate，初始化或推理失败时切换到 LiteRT CPU。一级没有可信的鸟身候选时由 FastestDet 兜底。识别在手机本地进行。USB 协议、Android 接入和模型训练分别见 [协议文档](docs/usb-af-protocol.md)、[Android 接入说明](docs/android-usb-af.md) 和 [模型训练](training/README.md)。

## 构建

使用 JDK 17 或更高版本、Android SDK 36 和 NDK `28.0.12674087`。最低系统版本为 Android 7.0（API 24），USB 识别还需手机支持 USB Host／OTG。Gradle 使用 ndk-build 编译模型库，不需要 CMake。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

LSS 智能设备握手参考 [furble 的 NikonSmart 实现](https://github.com/gkoh/furble/blob/0cac22aacc3d9ef250be40849118af78a5f39f27/lib/furble/NikonSmart.cpp)。MIT 声明位于 `app/src/main/assets/furble-LICENSE.txt`，并打包到 APK 中。

FastestDet 定点回退模型沿用固件开发分支的桌面 USB 检测器。APK 包含 arm64-v8a、armeabi-v7a 和 x86_64 的模型运行库。FastestDet 的 MIT 声明位于 `app/src/main/assets/FastestDet-LICENSE.txt`。
