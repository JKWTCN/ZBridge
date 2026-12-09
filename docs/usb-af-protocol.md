# ZBridge USB 外接识别协议 v2

本文以开发提交 `04919fa` 的相机模块为准。适用 Z 7II C 1.70、r4 模块宿主，以及「宽区域 AF（外接）」／「自动区域 AF（外接）」。两种区域均支持照片 AF-S 和 AF-C。协议传输灰度帧与检测框；启动对焦、镜头驱动、AF-S 锁定及 AF-C 连续对焦由相机原厂流程负责。

## 1. 连接流程

1. 相机选择照片 AF-S 或 AF-C、一个外接 AF 区域，USB 模式设为 MTP/PTP。
2. 手机通过 OTG／USB Host 连接。蓝牙配对不是此协议的前提。
3. 找到 USB `VID=0x04B0, PID=0x044B`。申请 Android 的 USB 设备访问授权。
4. 声明接口：class 6、subclass 1、protocol 1、alternate setting 0。使用该接口的 Bulk OUT 和 Bulk IN；Interrupt IN 不用于本协议。
5. 用普通 PTP `OpenSession(0x1002)` 开会话：事务号 0，参数为非零 session ID（现有客户端使用 1）。成功后从事务号 1 开始严格串行处理命令。
6. 发送 `0x94E0` 零参数命令取帧。完成整笔 Data + Response 后，解析并识别。
7. 下一笔 `0x94E0` 同时提交上一张帧的结果，并取下一张可用帧。只保留一个待提交结果。
8. 停止时，在当前事务完整结束后发送 `CloseSession(0x1003)`，然后释放接口并关闭设备。事务失步、超时或拔线时关闭 USB 连接，不在原会话上盲目重试；重新连接后重新 OpenSession。

`OpenSession` 返回 `0x201E SessionAlreadyOpened` 时，表示相机已有会话。取得 USB 接口后可复用该会话，从事务号 1 继续；不要将它作为普通错误退出，也不要在取帧操作中把同一码当作成功。C 1.70 的此响应没有 SessionID 参数，不能要求返回参数 1 必须存在。Android 的 [MTP 客户端](https://android.googlesource.com/platform/frameworks/av/+/master/media/mtp/MtpDevice.cpp) 同样接受 OpenSession 的 AlreadyOpen 响应。

原厂 `0x10463E8E` 分派器在检查 OpenSession 时将保存的事务号同步为请求的 0，`0x104797B8` 准备函数发现已有会话后回复 `201E` 并保留原会话 ID。已在原厂 ARM 回放中验证：会话 ID=7、旧事务号=73 时，OpenSession(事务 0) 回复 `201E`，随后事务 1 的外接命令通过通用分派校验；此回放将命令执行及传输作为边界，未观察 Android 系统在实机上创建会话的过程。

USB Host 的权限和端点管理参考 [Android USB Host 文档](https://developer.android.com/develop/connectivity/usb/host)。I/O 放在后台线程。单次 Bulk 读写限制为 16 KiB，以覆盖 Android 7／8 的 [bulkTransfer 长度限制](https://developer.android.com/reference/android/hardware/usb/UsbDeviceConnection#bulkTransfer(android.hardware.usb.UsbEndpoint,%20byte[],%20int,%20int))。USB 分包与 PTP 容器边界无关，必须自行缓存和重组。

读取失败时，ZBridge 显示操作码、事务号、收包阶段和已收字节数。`0x1002 #0` 是开会话，`0x94E0` 是取景交换。取景数据已收齐后，相机还需要回一份 PTP 响应。

## 2. PTP 容器

所有整数为小端。命令、数据、响应都使用 12 字节头：

| 偏移 | 长度 | 字段 |
| --- | --- | --- |
| 0 | 4 | 容器总字节数，含头 |
| 4 | 2 | 类型：1 Command、2 Data、3 Response |
| 6 | 2 | Command/Data 的操作码，或 Response 的返回码 |
| 8 | 4 | transaction ID，必须与本笔命令相同 |
| 12 | 其余 | 命令参数、数据载荷或响应参数 |

`0x94E0` 是 device-to-host 数据阶段：手机只发送 Command，相机先发送操作码同为 `0x94E0` 的 Data，再发送 Response。失败时可能直接返回 Response。每次必须读完 Response 才能发送下一笔命令。容器可能跨多次 USB 读取，也可能一次读取包含多个容器；空 USB 包不是空的 PTP 容器。

`OpenSession` 示例（session ID=1）：

```text
10 00 00 00 01 00 02 10 00 00 00 00 01 00 00 00
```

首笔取帧，transaction ID=1：

```text
0c 00 00 00 01 00 e0 94 01 00 00 00
```

## 3. 0x94E0 请求

| 参数数 | 命令总长 | 参数 | 含义 |
| --- | --- | --- | --- |
| 0 | 12 | 无 | 只取帧，不修改已有结果 |
| 1 | 16 | source_tick | 该源帧漏检，清除当前外接结果 |
| 5 | 32 | source_tick, cx, cy, width, height | 回传一个检测框 |

其他参数个数返回 PTP `0x201D`。不得为没有源帧的漏检发送 tick=0；没有帧时使用零参数取帧。

`source_tick` 原样回传相机最近一次交付的非零 tick，它是相机的 32 位毫秒时钟，不能替换成手机时间、流水号或相机画面序号。计算时钟差时按 uint32 回绕处理。

四个框字段均为 uint32 容器中的 Q16 值，合法范围 `0..65535`。含义是**整张 384×256 源帧**上的中心和宽高，不是裁剪 ROI 内的局部坐标，不是左上角和右下角。示例像素中心 `(192,128)`、宽高 `(64,48)` 对应 `(32768,32768,10923,12288)`。像素转 Q16 可用 `ceil(pixel*65536/extent)` 并限制在 65535；解码为 `floor(q16*extent/65536)`。

相机将宽高裁到画面内，裁剪后宽高不足 2 像素时拒绝。宽区域检查的是**框中心**，框本身可越出活动矩形。客户端必须先在 ROI 内选最佳候选，再回传；只对全画面最高分框做事后过滤，会漏掉较低分的框内目标。

## 4. 响应载荷

v2 头为 76 字节，即 19 个 uint32。以下偏移均相对 **Data 容器的载荷起点**：

| 偏移 | 字段 | 含义 |
| --- | --- | --- |
| 0 | magic | 固定 `0x4255325A` |
| 4 | version | 2 |
| 8 | width | 384 |
| 12 | height | 256 |
| 16 | tick | 本次交付的新帧 tick；0 表示没有帧 |
| 20 | age_ms | 交付时源帧已经过去的毫秒数；无帧时为 0 |
| 24 | keys | bit 0：SW1；bit 1：AF-ON；记录按键状态，不是手机应发送的按键命令 |
| 28 | result_status | 对**本次命令所提交结果**的处理状态，见下表 |
| 32 | candidates_200 | `0x200` 作业收到的外接候选累计数 |
| 36 | candidates_203 | `0x203` 作业收到的外接候选累计数 |
| 40 | candidates_203_with_af_on | AF-ON 按下时 `0x203` 收到的候选累计数 |
| 44 | applied_tick | 最近一次新源帧首次提交给 AF 的 tick |
| 48 | applied_age_ms | 该次首次提交时，距离源帧采样的毫秒数 |
| 52 | left | 本次源帧活动 ROI 的左边界 |
| 56 | top | 上边界 |
| 60 | right | 右边界，不含此列 |
| 64 | bottom | 下边界，不含此行 |
| 68 | focus | 1=AF-S，2=AF-C；无帧时不要依赖此字段判断合法工作模式 |
| 72 | area | 4=宽区域，6=自动区域 |
| 76 | pixels | 仅 tick 非零时存在，固定 98,304 字节，行优先 8 位灰度，步长 384，无额外行头 |

有帧时必须满足 `0≤left<right≤384`、`0≤top<bottom≤256`，自动区域 ROI 为 `(0,0,384,256)`。无帧时四个 ROI 字段为 0，应跳过推理，等待约 25 ms 再零参数轮询。整笔 v2 Data 容器最大为 98,392 字节（12+76+98,304），载荷长度只能是 76 或 98,380。

v1 兼容：version=1 时只有前 13 个字段，头长 52；其后立即是像素。未提供 ROI／focus，现有 v1 模块只用于 AF-C 自动区域。新客户端可按全画面 ROI 读取，界面显示模式未知，不应虚构 AF-S 或宽区域能力。旧客户端不能把 v2 的额外 24 字节误当像素。

### result_status 与 PTP 返回码

| status | 名称 | 行为 |
| --- | --- | --- |
| 0 | none | 本次没有提交结果 |
| 1 | accepted | 框已收下；不等于 AF 已使用或镜头已合焦 |
| 2 | expired | 帧号不匹配、已切换模式、过期或当前不处于外接取景；等待新帧后继续 |
| 3 | invalid | Q16 超范围、框过小或中心不在导出／当前 ROI 内；不使用这个框 |
| 4 | busy | 结果锁被占用；此结果未写入，继续处理下一帧即可 |
| 5 | miss | 有效源帧的漏检已收下，清除旧目标 |

PTP `0x2001` 表示事务成功，此时仍需检查载荷中的 status。`0x2005` 一般表示未加载支持模块或没有选外接区域；提示用户检查相机设置并停止当前连接。`0x2007` 表示数据发送不完整，`0x201D` 表示请求长度错误；二者都结束连接，排查后重连。其它非 OK 响应保留十六进制返回码供排查，不将其当成成功帧。

## 5. 时效与状态管理

- 源帧在相机采样后 500 ms 内才可接收。计时包括相机排队、USB 传输、手机推理和结果回传，不能只计推理用时。
- 源帧 180 ms 内的有效结果可直接使用；之后由后续持有帧进行局部图案核对，500 ms 后停止使用。手机不必实现这段相机侧核对。
- 结果必须匹配最近导出的 tick、当前选择代次和 AF-S／AF-C。宽区域同时检查导出时及提交时的活动矩形；随后出框和 AF 交接继续检查当前 ROI。
- 进入菜单时可能连续返回空帧；不要因此切换到蓝牙取图、开启视频取景或重置相机。
- 明确漏检时发送一参数，避免保留上一张图的目标；没有新帧时发送零参数。不要缓存一串已过期结果追赶相机。
- 拔线、CloseSession 或发送失败后，相机停用该连接的结果。手机取消任务、退后台或出错时释放相机，重连后不重发旧结果。
- 候选计数表示模块到原厂 AF 的交接次数。同一检测可被多个作业复用，不能将计数当作帧率、对焦次数或合焦证明。

串行主循环：

```text
pending = []
while 用户保持识别且 App 在前台:
    frame = 完成整个 0x94E0(pending) 事务
    校验 PTP、协议版本、长度、帧号和 ROI
    if frame.tick == 0:
        pending = []
        等待 25 ms
        continue
    box = 识别整张灰度帧，并在 frame.roi 内选择最佳目标
    pending = [frame.tick] if 漏检 else [frame.tick, box.cx, box.cy, box.width, box.height]
```

协议本身允许手机采用其它检测器，但只传一条框。ZBridge 首次接入复用此前桌面 USB 版的 FastestDet 鸟身模型，不能将此协议的通用框接口误称为已经支持全部主体类别。
