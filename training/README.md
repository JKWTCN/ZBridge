# ZBridge 鸟类对焦模型

`bird_body.tflite` 接收缩到 192×128 的灰度整帧。一级模型输出鸟身中心和宽高。APK 使用这些坐标在 384×256 的取景源帧中裁剪外扩 25% 的鸟身区域。`bird_parts.tflite` 接收缩放后的 128×128 灰度局部图，输出鸟眼中心和通过可见地标估算的鸟头框。

模型用 CUDA 版 PyTorch 训练，用 TensorFlow 2.19.1 导出浮点 LiteRT。转换时比较 LiteRT 和 PyTorch 的输出。训练依赖 Python 3.12、NumPy 和 OpenCV。运行时 GPU 兼容性、驱动回退和日志见 [Android 接入说明](../docs/android-usb-af.md)。

## 一级鸟身

解出 FBD-SV-2024 的 `labels.rar`，为 `--fbd-labels` 指定包含 `train` 和 `val` 的 `labels` 目录。GBDD1433-2023 保持原始 `annotaions` 和 `images_mhx` 结构。训练从 GBDD 的 base 集和 FBD 的 train 视频抽样。用 GBDD novel 集和 FBD val 视频选取检查点。

```powershell
$python = 'C:\Users\15056\AppData\Local\Programs\Python\Python312\python.exe'
$birds = 'D:\code\数据集\鸟类'
& $python training/train_birds.py body body.pt --gbdd "$birds\GBDD1433-2023" --fbd "$birds\FBD-SV-2024" --fbd-labels 'D:\path\to\labels' --epochs 16
& $python training/train_birds.py body body.pt --export app/src/main/assets/bird_body.tflite
```

`--evaluate` 可单独在 `--gbdd` 或 `--fbd` 上统计单帧最高分鸟身框的结果。命中要求与任一标注框的交并比至少为 0.50。该指标会受到取景中极小鸟身的几像素定位偏差影响。

当前训练通过 GBDD 取 14,376 个样本，从 FBD-SV-2024 的 3,011 帧生成 6,022 个增强样本。比较两种检测器时，使用模拟相机采样的 384×256 灰度帧。应用优先采用模型分数高于 0.38 且宽高均至少 20 个源像素的候选，其余由 FastestDet 兜底。这一门槛保留了小目标原有路径。

| 验证样本 | FastestDet 对焦中心在标注框内 | 新模型加回退对焦中心在标注框内 |
| --- | ---: | ---: |
| GBDD novel，1,397 张 | 845 | 1,144 |
| FBD val，572 帧 | 9 | 12 |

FBD 验证帧含大量远距离小鸟。在 572 帧中，只有 267 帧至少有一只鸟的标注框宽高均达到 6 个源像素。该验证结果来自数据集回放，实机 USB 端到端时延和实际合焦效果仍待测量。

## 二级鸟头和鸟眼

二级模型使用 CUB-200-2011 的 5,286 张训练图，生成 15,858 个灰度裁剪。官方训练集中的 708 张留作选权重和设置阈值，官方测试集的 5,794 张留作最终评估。RTX 4060 运行了 20 轮训练，导出验证损失最低的第 4 轮权重。眼睛以可见眼点为准，头框由头顶、前额、后颈、眼点、喉部中可见的地标估算。 [CUB-200-2011 数据与标注](https://data.caltech.edu/records/65de6-vp158)

```powershell
& $python training/train_birds.py parts parts.pt --cub "$birds\CUB_200_2011" --epochs 20
& $python training/train_birds.py parts parts.pt --cub "$birds\CUB_200_2011" --evaluate
& $python training/train_birds.py parts parts.pt --export app/src/main/assets/bird_parts.tflite
```

部署阈值采用验证集选出的鸟眼 0.60 和鸟头 0.42。`--evaluate` 用标注鸟身框裁剪，适合单独核查二级模型。下表用两份导出的 LiteRT 权重回放官方测试集，把原图转为 384×256 灰度帧，再使用一级实际输出的鸟身框裁剪。鸟眼命中要求距任一可见眼点不超过 5 个局部输入像素，鸟头命中要求距标注地标拟合出的头部中心不超过 10 个局部输入像素，鸟身命中要求中心落在标注框内。

| 最终选择 | 帧数 | 命中 |
| --- | ---: | ---: |
| 鸟眼 | 1,223 | 1,161（94.9%） |
| 鸟头 | 1,501 | 1,360（90.6%） |
| 鸟身 | 2,397 | 2,312（96.5%） |
| 无目标 | 673 | |

5,794 张测试图中，2,724 张输出鸟眼或鸟头。鸟眼阈值偏重定位准确性。在有可见眼点的 5,623 张图中，有 1,161 张正确输出鸟眼。结果基于静态图回放，实机目标移动、合焦与 GPU 延迟待验证。
