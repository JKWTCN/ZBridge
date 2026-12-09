"""Train and export ZBridge's grayscale Live View detectors."""

import argparse
from collections import defaultdict
from pathlib import Path
import json
import math
import xml.etree.ElementTree as ET

import cv2
import numpy as np
import torch
from torch import nn
from torch.nn import functional as F


SPECS = {"body": (192, 128, 8, 1), "parts": (128, 128, 4, 2)}
ROI_SCALE = 1.25


class Conv(nn.Sequential):
    def __init__(self, cin, cout, stride=1):
        super().__init__(nn.Conv2d(cin, cout, 3, stride, padding=int(stride == 1), bias=False),
                         nn.BatchNorm2d(cout), nn.ReLU())
        self.stride = stride

    def forward(self, x):
        # Even input dimensions use TensorFlow's SAME alignment when strided.
        return super().forward(F.pad(x, (0, 1, 0, 1)) if self.stride == 2 else x)


class Detector(nn.Module):
    def __init__(self, stage):
        super().__init__()
        self.parts = stage == "parts"
        self.stem = nn.ModuleList([Conv(1, 12, 2), Conv(12, 24, 2), Conv(24, 32, 2),
                                   Conv(32, 48, 2), Conv(48, 64, 2), Conv(64, 64), Conv(64, 64)])
        self.fuse8 = Conv(32 + 64, 48)
        self.fuse4 = Conv(24 + 48, 32) if self.parts else None
        self.output = nn.Conv2d(32 if self.parts else 48, 10 if self.parts else 5, 1)
        with torch.no_grad():
            self.output.bias[::5].fill_(-3)

    def forward(self, x):
        features = []
        for layer in self.stem:
            x = layer(x)
            features.append(x)
        x = self.fuse8(torch.cat((features[2], F.interpolate(x, scale_factor=4)), dim=1))
        if self.parts:
            x = self.fuse4(torch.cat((features[1], F.interpolate(x, scale_factor=2)), dim=1))
        return self.output(x)


def gray(path):
    # imread on Windows cannot open paths containing non-ASCII characters.
    return cv2.imdecode(np.fromfile(path, np.uint8), cv2.IMREAD_GRAYSCALE)


def cub_records(root):
    files = dict(line.split(maxsplit=1) for line in (root / "images.txt").read_text().splitlines())
    split = dict(line.split() for line in (root / "train_test_split.txt").read_text().splitlines())
    parts = defaultdict(dict)
    for line in (root / "parts/part_locs.txt").read_text().splitlines():
        image, part, x, y, visible = line.split()
        if visible == "1":
            parts[image][int(part)] = (float(x) - 1, float(y) - 1)
    for line in (root / "bounding_boxes.txt").read_text().splitlines():
        image, *box = line.split()
        x, y, w, h = map(float, box)
        yield root / "images" / files[image], (x - 1, y - 1, w, h), parts[image], split[image] == "1"


def gbdd_records(root, train):
    name = "base_train_new.json" if train else "novel_new.json"
    data = json.loads((root / "annotaions" / name).read_bytes())
    boxes = defaultdict(list)
    for annotation in data["annotations"]:
        if not annotation.get("iscrowd"):
            boxes[annotation["image_id"]].append(annotation["bbox"])
    images = sorted(data["images"], key=lambda image: image["file_name"])
    for image in images:
        yield root / "images_mhx/images_mhx" / image["file_name"], boxes[image["id"]]


def fbd_records(root, labels, train):
    split = "train" if train else "val"
    by_video = defaultdict(list)
    for path in (labels / split).glob("*.xml"):
        by_video[path.stem.rsplit("_", 1)[0]].append(path)
    for video in sorted((root / "videos" / split).glob("*.mp4")):
        annotations = sorted(by_video[video.stem])
        capture = cv2.VideoCapture(str(video))
        try:
            for path in annotations[::max(8, len(annotations) // 12)]:
                capture.set(cv2.CAP_PROP_POS_FRAMES, int(path.stem.rsplit("_", 1)[1]))
                ok, image = capture.read()
                if ok:
                    boxes = []
                    for box in ET.parse(path).findall(".//bndbox"):
                        x, y, right, bottom = (float(box.findtext(key)) for key in
                                               ("xmin", "ymin", "xmax", "ymax"))
                        boxes.append((x, y, right - x, bottom - y))
                    yield cv2.cvtColor(image, cv2.COLOR_BGR2GRAY), boxes
        finally:
            capture.release()


def body_sample(image, boxes, rng, train, flight=False):
    width, height, _, _ = SPECS["body"]
    image_h, image_w = image.shape
    scale_range = (.94, 1.12) if flight else (.58, 1.15)
    scale = rng.uniform(*scale_range) if train else 1
    sx, sy = scale * width / image_w, scale * height / image_h
    tx, ty = (width * (1 - scale) / 2, height * (1 - scale) / 2)
    if train:
        tx += rng.uniform(-.08, .08) * width
        ty += rng.uniform(-.08, .08) * height
    # Emulate camera sampling first, then the same half-pixel resize used on Android.
    camera = cv2.resize(image, (384, 256), interpolation=cv2.INTER_AREA)
    if train:
        camera_scale = scale * .5
        transform = np.float32([[camera_scale, 0, tx + (camera_scale - 1) / 2],
                               [0, camera_scale, ty + (camera_scale - 1) / 2]])
        image = cv2.warpAffine(camera, transform, (width, height),
                               borderValue=int(np.median(camera[::8, ::8])))
    else:
        image = cv2.resize(camera, (width, height), interpolation=cv2.INTER_LINEAR)
    targets = []
    for x, y, w, h in boxes:
        x1, y1 = max(0, x * sx + tx), max(0, y * sy + ty)
        x2, y2 = min(width, (x + w) * sx + tx), min(height, (y + h) * sy + ty)
        if x2 - x1 >= 3 and y2 - y1 >= 3:
            targets.append((0, (x1 + x2) / 2, (y1 + y2) / 2, x2 - x1, y2 - y1))
    return image, targets


def part_sample(image, box, parts, rng, train):
    width, height, _, _ = SPECS["parts"]
    x, y, w, h = box
    # Approximate the number of pixels a distant bird occupies on a 384x256 frame.
    max_side = rng.uniform(35, 240) if train else 160
    scale = min(1, max_side / max(w, h))
    if scale < 1:
        image = cv2.resize(image, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    x, y, w, h = (value * scale for value in box)
    padding = ROI_SCALE * (rng.uniform(.84, 1.19) if train else 1)
    jitter_x, jitter_y = rng.uniform(-.13, .13, 2) if train else (0, 0)
    left = max(0, int(x + w * (.5 - padding / 2 + jitter_x)))
    top = max(0, int(y + h * (.5 - padding / 2 + jitter_y)))
    right = min(image.shape[1], math.ceil(x + w * (.5 + padding / 2 + jitter_x)))
    bottom = min(image.shape[0], math.ceil(y + h * (.5 + padding / 2 + jitter_y)))
    if right - left < 4 or bottom - top < 4:
        return None
    sx, sy = width / (right - left), height / (bottom - top)
    roi = cv2.resize(image[top:bottom, left:right], (width, height), interpolation=cv2.INTER_LINEAR)
    points = {part: ((px * scale - left) * sx, (py * scale - top) * sy)
              for part, (px, py) in parts.items()}
    eyes = [points[part] for part in (7, 11) if part in points]
    head = [points[part] for part in (5, 6, 7, 10, 11, 15) if part in points]
    # CUB has eye landmarks and other head landmarks, with no annotated head box.
    targets = [(0, px, py, 7, 7) for px, py in eyes]
    if len(head) >= 2:
        low, high = np.min(head, axis=0), np.max(head, axis=0)
        cx, cy = (low + high) / 2
        hw, hh = np.clip((high - low) * 1.4 + 7, 10, 58)
        targets.append((1, cx, cy, hw, hh))
    return roi, targets


def prepare(args, train, test=False):
    rng = np.random.default_rng(42 if train else 43)
    images, annotations = [], []

    def add(sample):
        if sample is None:
            return
        image, targets = sample
        if train and rng.random() < .5:
            image = image[:, ::-1]
            targets = [(c, image.shape[1] - x, y, w, h) for c, x, y, w, h in targets]
        if train:
            image = np.clip(image.astype(np.float32) * rng.uniform(.72, 1.24) + rng.uniform(-22, 17),
                            0, 255).astype(np.uint8)
        images.append(image.copy())
        annotations.append(targets)

    if args.stage == "body" and args.gbdd:
        records = list(gbdd_records(args.gbdd, train))
        for index in rng.permutation(len(records))[:args.gbdd_limit if train else 1600]:
            path, boxes = records[index]
            image = gray(path) if path.is_file() else None
            if image is not None:
                add(body_sample(image, boxes, rng, train))
                if train and rng.random() < .30:
                    h, w = image.shape
                    cx, cy = rng.integers(0, w // 2 + 1), rng.integers(0, h // 2 + 1)
                    if not any(bx < cx + w // 2 and bx + bw > cx and by < cy + h // 2 and by + bh > cy
                               for bx, by, bw, bh in boxes):
                        add(body_sample(image[cy:cy + h // 2, cx:cx + w // 2], [], rng, train))
        print(f"GBDD {'train' if train else 'eval'}: {len(images)}", flush=True)
    if args.stage == "body" and args.fbd:
        before = len(images)
        for image, boxes in fbd_records(args.fbd, args.fbd_labels, train):
            for _ in range(2 if train else 1):
                add(body_sample(image, boxes, rng, train, flight=True))
        print(f"FBD {'train' if train else 'eval'}: {len(images) - before}", flush=True)
    if args.cub and (args.stage == "parts" or train):
        before = len(images)
        for index, (path, box, parts, is_train) in enumerate(cub_records(args.cub)):
            # Hold out part of the official training set for checkpoint selection.
            in_split = not is_train if test else is_train and (index % 8 != 0) == train
            if not in_split:
                continue
            image = gray(path)
            if image is None:
                continue
            if args.stage == "body":
                add(body_sample(image, [box], rng, train))
            else:
                for _ in range(3 if train else 1):
                    add(part_sample(image, box, parts, rng, train))
        print(f"CUB {'train' if train else 'eval'}: {len(images) - before}", flush=True)
    if not images:
        raise ValueError("No readable images for the selected stage and split")
    max_objects = max(1, max(map(len, annotations)))
    rows = np.full((len(images), max_objects, 5), -1, np.float32)
    for i, targets in enumerate(annotations):
        if targets:
            rows[i, :len(targets)] = targets
    return torch.from_numpy(np.stack(images)), torch.from_numpy(rows)


def loss(prediction, rows, stride, classes):
    n, _, h, w = prediction.shape
    prediction = prediction.float().reshape(n, classes, 5, h, w)
    logits = prediction[:, :, 0]
    labels = torch.zeros_like(logits)
    channel, x, y, bw, bh = rows.transpose(1, 2).unbind(1)
    valid = (channel >= 0) & (x >= 0) & (x < w * stride) & (y >= 0) & (y < h * stride)
    batch, obj = valid.nonzero(as_tuple=True)
    c = channel[batch, obj].long()
    x, y = x[batch, obj] / stride, y[batch, obj] / stride
    ix, iy = x.long(), y.long()
    labels[batch, c, iy, ix] = 1
    neg_weight = (1 - F.max_pool2d(labels, 3, stride=1, padding=1) * .8) * (1 - labels) + labels
    prob = logits.sigmoid()
    focal = (F.binary_cross_entropy_with_logits(logits, labels, reduction="none") *
             (prob - labels).square() * neg_weight).sum() / max(len(batch), 1)
    if not len(batch):
        return focal
    target = torch.stack((x - ix, y - iy, (bw[batch, obj] / stride).log(),
                          (bh[batch, obj] / stride).log()), dim=1)
    return focal + F.smooth_l1_loss(prediction[batch, c, 1:, iy, ix], target, beta=.2) * 3


def train(args):
    torch.manual_seed(42)
    cv2.setNumThreads(1)
    torch.backends.cudnn.benchmark = True
    _, _, stride, classes = SPECS[args.stage]
    train_images, train_rows = (value.cuda() for value in prepare(args, True))
    eval_images, eval_rows = (value.cuda() for value in prepare(args, False))
    model = Detector(args.stage).cuda().to(memory_format=torch.channels_last)
    optimizer = torch.optim.AdamW(model.parameters(), lr=.003, fused=True)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.epochs, eta_min=.00015)
    scaler = torch.amp.GradScaler("cuda")
    best = math.inf
    for epoch in range(args.epochs):
        model.train()
        for batch in torch.randperm(len(train_images), device="cuda").split(args.batch):
            optimizer.zero_grad(set_to_none=True)
            with torch.autocast("cuda", dtype=torch.float16):
                prediction = model(train_images[batch, None].float() / 255)
                error = loss(prediction, train_rows[batch], stride, classes)
            scaler.scale(error).backward()
            scaler.step(optimizer)
            scaler.update()
        scheduler.step()
        model.eval()
        with torch.inference_mode(), torch.autocast("cuda", dtype=torch.float16):
            indices = torch.arange(len(eval_images), device="cuda").split(args.batch)
            errors = [loss(model(eval_images[i, None].float() / 255), eval_rows[i], stride, classes)
                      for i in indices]
            score = torch.stack(errors).mean().item()
        print(f"{args.stage} {epoch + 1}/{args.epochs}  train={error.item():.3f}  eval={score:.3f}", flush=True)
        if score < best:
            best = score
            torch.save(model.state_dict(), args.checkpoint)


def evaluate(args):
    """Score the highest-ranked candidate of each class, as the camera uses one target."""
    cv2.setNumThreads(1)
    _, _, stride, classes = SPECS[args.stage]
    images, rows = prepare(args, False, test=True)
    model = Detector(args.stage).cuda().eval()
    model.load_state_dict(torch.load(args.checkpoint, weights_only=True))
    positives = np.zeros(classes, dtype=int)
    thresholds = (.20, .30, .32, .38, .42, .45, .55, .60)
    sent = np.zeros((classes, len(thresholds)), dtype=int)
    correct = np.zeros_like(sent)
    with torch.inference_mode():
        for images_batch, rows_batch in zip(images.split(args.batch), rows.split(args.batch)):
            outputs = model(images_batch[:, None].cuda().float() / 255).cpu().numpy()
            for output, truth in zip(outputs, rows_batch.numpy()):
                for kind in range(classes):
                    grid = output[kind * 5:kind * 5 + 5]
                    iy, ix = np.unravel_index(grid[0].argmax(), grid[0].shape)
                    logit, dx, dy, lw, lh = grid[:, iy, ix]
                    center = (np.array((ix, iy)) + np.clip((dx, dy), 0, .999)) * stride
                    expected = truth[truth[:, 0] == kind, 1:]
                    positives[kind] += len(expected) > 0
                    match = False
                    if args.stage == "body" and len(expected):
                        size = np.exp(np.clip((lw, lh), -4, 4)) * stride
                        centers, sizes = expected[:, :2], expected[:, 2:]
                        overlap = np.maximum(0, np.minimum(center + size / 2, centers + sizes / 2) -
                                             np.maximum(center - size / 2, centers - sizes / 2)).prod(axis=1)
                        match = np.any(overlap / (size.prod() + sizes.prod(axis=1) - overlap) >= .5)
                    if args.stage == "parts" and len(expected):
                        radius = 5 if kind == 0 else 10
                        match = np.any(np.linalg.norm(expected[:, :2] - center, axis=1) <= radius)
                    selected = logit > np.log(np.array(thresholds) / (1 - np.array(thresholds)))
                    sent[kind] += selected
                    correct[kind] += selected & match
    for kind, name in enumerate(("body",) if args.stage == "body" else ("eye", "head")):
        for i, threshold in enumerate(thresholds):
            print(f"{name} threshold={threshold:.2f} correct={correct[kind, i]} "
                  f"sent={sent[kind, i]} positives={positives[kind]}")


def export(args):
    import tensorflow as tf

    width, height, _, _ = SPECS[args.stage]
    torch.set_num_threads(2)
    tf.config.threading.set_intra_op_parallelism_threads(2)
    tf.config.threading.set_inter_op_parallelism_threads(2)
    model = Detector(args.stage).eval()
    model.load_state_dict(torch.load(args.checkpoint, map_location="cpu", weights_only=True))

    def conv(layer, x):
        if isinstance(layer, Conv):
            source = torch.nn.utils.fusion.fuse_conv_bn_eval(layer[0], layer[1])
            strides, activation = layer.stride, "relu"
        else:
            source, strides, activation = layer, 1, None
        target = tf.keras.layers.Conv2D(source.out_channels, source.kernel_size, strides=strides,
                                        padding="same", activation=activation, trainable=False)
        result = target(x)
        target.set_weights([source.weight.detach().permute(2, 3, 1, 0).numpy(),
                            source.bias.detach().numpy()])
        return result

    inputs = x = tf.keras.Input(batch_shape=(1, height, width, 1))
    features = []
    for layer in model.stem:
        x = conv(layer, x)
        features.append(x)
    x = tf.keras.layers.Resizing(height // 8, width // 8, interpolation="nearest")(x)
    x = conv(model.fuse8, tf.keras.layers.Concatenate()([features[2], x]))
    if model.parts:
        x = tf.keras.layers.Resizing(height // 4, width // 4, interpolation="nearest")(x)
        x = conv(model.fuse4, tf.keras.layers.Concatenate()([features[1], x]))
    keras_model = tf.keras.Model(inputs, conv(model.output, x))
    converter = tf.lite.TFLiteConverter.from_keras_model(keras_model)
    binary = converter.convert()
    lite = tf.lite.Interpreter(model_content=binary, num_threads=2)
    lite.allocate_tensors()
    input_id = lite.get_input_details()[0]["index"]
    output_id = lite.get_output_details()[0]["index"]
    sample = np.random.default_rng(0).random((1, height, width, 1), dtype=np.float32)
    lite.set_tensor(input_id, sample)
    lite.invoke()
    expected = model(torch.from_numpy(sample).permute(0, 3, 1, 2)).detach().permute(0, 2, 3, 1).numpy()
    np.testing.assert_allclose(lite.get_tensor(output_id), expected, atol=.001, rtol=.001)
    args.export.write_bytes(binary)
    print(f"Exported {args.export} ({len(binary)} bytes); LiteRT output matches PyTorch.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=SPECS)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("--cub", type=Path)
    parser.add_argument("--gbdd", type=Path)
    parser.add_argument("--gbdd-limit", type=int, default=16000)
    parser.add_argument("--fbd", type=Path)
    parser.add_argument("--fbd-labels", type=Path)
    parser.add_argument("--epochs", type=int, default=20)
    parser.add_argument("--batch", type=int, default=96)
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--export", type=Path)
    action.add_argument("--evaluate", action="store_true")
    options = parser.parse_args()
    if options.fbd and not options.fbd_labels:
        parser.error("--fbd requires --fbd-labels")
    if options.export:
        export(options)
    elif options.evaluate:
        evaluate(options)
    else:
        train(options)
