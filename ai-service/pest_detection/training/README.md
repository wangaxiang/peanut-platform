# 花生八类病虫害 YOLOv8 / YOLO11 微调

## 数据收集

- 在 [Roboflow Universe 的 Groundnut Disease Detection](https://universe.roboflow.com/object-detection-alebl/groundnut-disease-detection) 筛选带框的花生现场照片。逐一检查数据授权、框质量和类别定义，尤其确认源数据中的 `root_rot` 框确实符合这里的茎腐病定义。
- 从 [IP102 原作者仓库](https://github.com/xpwu95/IP102) 获取目标检测标注，选择实际对应四类虫害的图像，确认虫态及使用授权。仅有整图类别的照片须先标框。验证集优先使用独立地块的花生实拍。
- 补充已确认无目标的健康叶片、杂草和田间背景，保留空的同名 `.txt`。切分前将同一原图的裁切、连拍和增强副本去重，避免跨集合泄漏。管理员导出的 ZIP 可作为候选池。清洗器跳过没有标签文件的分类补判图，保留专家判为误报的空标签负样本。

## RTX 3050 Laptop（4 GB）三步

1. 在仓库根目录准备 Python 虚拟环境。用 [PyTorch 安装选择器](https://pytorch.org/get-started/locally/) 安装与驱动匹配的 CUDA 版 PyTorch，再装训练依赖。

   ```powershell
   python -m pip install "ultralytics>=8.4,<9" pillow pi-heif pyyaml onnx "onnxruntime==1.22.1"
   python -c "import torch; print(torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CUDA unavailable')"
   ```

2. 按相同相对路径归档图片与 YOLO 标注。数字类别需要提供原始 `classes.txt` 或 `--aliases` 映射 JSON。映射例如 `{"0":"early_leaf_spot","7":"bollworm"}`，也可直接写目标数字 ID。

   ```powershell
   python ai-service/pest_detection/training/prepare_dataset.py --images data/raw/images --labels data/raw/labels --classes data/raw/classes.txt --output data/peanut-yolo
   ```

   工具将图片近似分层为 8:1:1。极少样本的类别可能无法覆盖全部集合，训练前查看输出的类别图片统计。

3. 启动微调。YOLOv8s 预训练底座仅用于训练。默认输入 640、批量 8、AMP 开启。CUDA 显存不足时脚本逐次减半批量后重试，最低降到 1。也可直接指定 `--batch 4`、`--batch 2` 或切换 `--base yolov8n.pt`。

   ```powershell
   python ai-service/pest_detection/training/train_yolov8.py --data data/peanut-yolo/peanut_pest.yaml
   ```

可用 `--base yolo11s.pt --copy-paste 0.15 --multi-scale --notes "YOLO11s 多尺度实验"` 对照 YOLOv8。消融分别关闭复制粘贴（`--copy-paste 0`）和多尺度（省略 `--multi-scale`）。复制粘贴只处理训练集，将已标框的目标裁块镜像到没有标注框的位置。每组使用相同数据划分和评估设置。

评估和导出均成功后，脚本发布 `.pt`、640×640 的同名 `.onnx`、`.metrics.json` 和 `.history.json`。Compose 将该目录挂载到 `/app/weights`。ONNX 文件不早于权重时，服务默认优先使用 ONNX Runtime。设置 `PEST_PREFER_ONNX=false` 可切回 PyTorch。未配置专用权重时上传返回 `MODEL_NOT_CONFIGURED`。

独立刷新验证指标时，填写实际底座名与已完成轮数。验证集缺失的类别以 `null` 表示 AP50。先把候选池重新划分为互斥集合，再报告验证指标。

```powershell
python ai-service/pest_detection/training/evaluate.py --data data/peanut-yolo/peanut_pest.yaml --model-arch yolov8s --epochs 100
```

加 `--publish-min-map50 0.70 --notes "验证集复测"` 可在实测 mAP50 达到指定门槛后追加版本历史。每类至少 5 个验证目标才从 F1 曲线取阈值，否则保留 0.45。

```powershell
python ai-service/pest_detection/training/export_onnx.py --weights ai-service/weights/peanut_pest_v8.pt --image path/to/photo.jpg
python ai-service/pest_detection/training/benchmark_slicing.py --data data/peanut-yolo/peanut_pest.yaml --weights ai-service/weights/peanut_pest_v8.pt
```

导出脚本用同一张图测量两个 CPU 后端的平均单图耗时。切片评测要求独立 `test` 集和配对标签。加 `--write-metrics` 可写回已存在的指标卡。切片 mAP50 使用置信度不低于 0.25 的候选，和训练验证器的低阈值 mAP50 口径不同。小目标召回使用确认层，切片数含全图推理。对于超大原图，固定策略增大步长并保留最多 16 个原尺寸窗口；全图推理覆盖窗口之间的间隔。

`/pest/detect` 可传 `slicing_mode` 和 `tta=true`。未运行 TTA 时其分歧字段为 null。NDVI 斑块用作巡检线索，视频发生率为检出目标的抽样帧比例。视频主图最长边为 1920 像素，检测框使用返回主图的像素坐标。

## 农艺融合训练

```powershell
python ai-service/pest_detection/training/train_fusion.py --data env_snapshots.jsonl --epochs 30
```

输入为逐行 JSON。每条提供 `field_id`、`vision_features.detections`、可选的 `vision_features.suspectedDetections`、`env_snapshot` 和终审 `label`。框的输入字段为 `name`、`confidence`、`areaRatio`，可选 `count`。`label` 接受已确认类别字符串、共存类别数组或表示确认无目标的空数组。`expert_pest_name` 可作为单类别标签别名，终审为 `rejected` 时按已确认负样本处理。演示样本只用于验证协议。

脚本按地块拆分训练和验证，默认随机遮蔽 30% 环境字段。指标卡分别记录观测、半缺和全缺条件下三种方法的 Top-1 准确率与易混类别误判率。评估使用验证地块的视觉候选，缺少候选的真实类别也计入错误。合成数据仅用于流程测试，田间效果需要实拍验证集。

服务读取 `/app/weights/agronomic_fusion.pt`，也可通过 `PEST_FUSION_MODEL_PATH` 指定路径。冷启动先验采用温湿度、叶湿与生育期的启发式对数似然，权重随读数时效衰减。不同产区或品种应使用真实标签重新验证这些规则。[UGA 花生叶湿与白绢病资料](https://site.extension.uga.edu/plowpoints/2020/06/initiating-a-fungicide-program-to-protect-peanuts-from-disease/) · [UGA 花生红蜘蛛资料](https://site.extension.uga.edu/peanutent/2014/07/spider-mites-in-peanut/)

Java 上传与视频接口接受 ISO 8601 `capturedAt`，设备抓拍入口还需要已绑定地块的 `deviceId`。自动记录保留时刻来源，历史照片缺少拍摄时间时会标记使用接收时刻。历史天气只能使用拍摄时已经发布且仍有效的缓存，缺失时写入掩码。
