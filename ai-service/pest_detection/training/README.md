# 花生八类病虫害 YOLOv8 微调

## 数据收集

- 在 [Roboflow Universe 的 Groundnut Disease Detection](https://universe.roboflow.com/object-detection-alebl/groundnut-disease-detection) 筛选带框的花生现场照片。逐一检查数据授权、框质量和类别定义，尤其确认源数据中的 `root_rot` 框确实符合这里的茎腐病定义。
- 从 [IP102 原作者仓库](https://github.com/xpwu95/IP102) 获取目标检测标注，选择实际对应四类虫害的图像，确认虫态及使用授权。仅有整图类别的照片须先标框。验证集优先使用独立地块的花生实拍。
- 补充已确认无目标的健康叶片、杂草和田间背景，保留空的同名 `.txt`。切分前将同一原图的裁切、连拍和增强副本去重，避免跨集合泄漏。管理员导出的 ZIP 可作为候选池。清洗器跳过没有标签文件的分类补判图，保留专家判为误报的空标签负样本。

## RTX 3050 Laptop（4 GB）三步

1. 在仓库根目录准备 Python 虚拟环境。用 [PyTorch 安装选择器](https://pytorch.org/get-started/locally/) 安装与驱动匹配的 CUDA 版 PyTorch，再装训练依赖。

   ```powershell
   python -m pip install ultralytics pillow pyyaml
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

评估成功后，脚本发布最优权重与指标卡到 `ai-service/weights/peanut_pest_v8.pt` 和 `ai-service/weights/peanut_pest_v8.metrics.json`。Compose 将该目录挂载到 `/app/weights`。服务在下一次请求时根据权重文件修改时间重载，容器可继续运行。缺少专用权重时，普通上传仍返回 `MODEL_NOT_CONFIGURED`。

独立刷新验证指标时，填写实际底座名与已完成轮数。验证集缺失的类别以 `null` 表示 AP50。先把候选池重新划分为互斥集合，再报告验证指标。

```powershell
python ai-service/pest_detection/training/evaluate.py --data data/peanut-yolo/peanut_pest.yaml --model-arch yolov8s --epochs 100
```
