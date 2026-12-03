"""Préentraîne un petit U-Net sur ISIC, puis l’adapte aux masques validés."""

import argparse
import base64
import csv
import hashlib
import json
from pathlib import Path
import re
from time import perf_counter

import cv2
import numpy as np
import torch
from torch import nn
from torch.nn import functional as F
from torch.utils.data import DataLoader, TensorDataset, WeightedRandomSampler

from evaluate_opencv import HERE, image_url


class SmallUNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.encoder = nn.ModuleList(self.block(a, b) for a, b in ((3, 12), (12, 24), (24, 48)))
        self.center = self.block(48, 64)
        self.decoder = nn.ModuleList(self.block(a, b) for a, b in ((112, 48), (72, 24), (36, 12)))
        self.output = nn.Conv2d(12, 1, 1)

    @staticmethod
    def block(inputs, outputs):
        return nn.Sequential(
            nn.Conv2d(inputs, outputs, 3, padding=1, bias=False), nn.BatchNorm2d(outputs), nn.ReLU(),
            nn.Conv2d(outputs, outputs, 3, padding=1, bias=False), nn.BatchNorm2d(outputs), nn.ReLU(),
        )

    def forward(self, image):
        skips = []
        for stage in self.encoder:
            image = stage(image)
            skips.append(image)
            image = F.max_pool2d(image, 2)
        image = self.center(image)
        for stage, skip in zip(self.decoder, reversed(skips)):
            image = F.interpolate(image, scale_factor=2, mode="bilinear", align_corners=False)
            image = stage(torch.cat((image, skip), dim=1))
        return self.output(image)


def decode(url):
    encoded = base64.b64decode(url.split(",", 1)[1], validate=True)
    pixels = cv2.imdecode(np.frombuffer(encoded, np.uint8), cv2.IMREAD_UNCHANGED)
    if pixels is None:
        raise ValueError("Image illisible.")
    return pixels


def alpha(url, shape):
    pixels = decode(url)
    if pixels.shape != (*shape, 4):
        raise ValueError("Dimensions ou canal alpha invalides.")
    return pixels[..., 3] >= 128


def to_dataset(images, masks):
    x = torch.from_numpy(np.ascontiguousarray(images.transpose(0, 3, 1, 2))).float() / 255
    cutoff = 127 if masks.max() > 1 else 0
    y = torch.from_numpy(np.ascontiguousarray(masks > cutoff)).float().reshape(-1, 1, *x.shape[-2:])
    return TensorDataset(x, y)


def public_data(path):
    with np.load(path, allow_pickle=False) as data:
        return [to_dataset(data[f"{split}_images"], data[f"{split}_label"]) for split in ("train", "val")]


def local_data(html, export):
    match = re.search(r"^const dataset = (.*);$", html.read_text(encoding="utf-8"), re.MULTILINE)
    photos = json.loads(match[1])
    annotations = json.loads(export.read_text(encoding="utf-8-sig"))
    if annotations.get("version") != 1 or annotations.get("dataset") != photos["dataset"]:
        raise ValueError("L’export ne correspond pas à cette revue.")
    rows = {row["id"]: row for row in photos["captures"]}
    examples = {}
    for item in annotations["masks"]:
        ident = item["capture"]
        row = rows[ident]
        shape = (row["height"], row["width"])
        if ident in examples or item["grain"] != row["grain"] or (item["height"], item["width"]) != shape:
            raise ValueError(f"Annotation incohérente pour la capture {ident}.")
        field = alpha(row["field"], shape)
        mask = alpha(item["mask"], shape) & field
        if not mask.any():
            raise ValueError(f"Masque vide pour la capture {ident}.")
        rgb = cv2.cvtColor(decode(row["image"]), cv2.COLOR_BGR2RGB)
        if rgb.shape[:2] != shape:
            raise ValueError(f"Photo incohérente pour la capture {ident}.")
        rgb[~field] = 0
        examples[ident] = (row, rgb, mask, field)
    return photos["dataset"], examples


def resize(image, size):
    return cv2.resize(image, (size, size), interpolation=cv2.INTER_AREA)


def training_data(examples, size):
    images = np.stack([resize(rgb, size) for _, rgb, _, _ in examples])
    masks = np.stack([resize(mask.astype(np.uint8) * 255, size) for _, _, mask, _ in examples])
    return to_dataset(images, masks)


def loss_fn(scores, target):
    p = scores.sigmoid()
    common = 2 * (p * target).sum((2, 3))
    dice = (common + 1) / (p.sum((2, 3)) + target.sum((2, 3)) + 1)
    return .7 * (1 - dice.mean()) + .3 * F.binary_cross_entropy_with_logits(scores, target)


def train_epoch(model, loader, optimizer):
    model.train()
    loss_sum = 0
    for image, mask in loader:
        if torch.rand(()) < .5:
            image, mask = image.flip((-1,)), mask.flip((-1,))
        if torch.rand(()) < .5:
            image, mask = image.flip((-2,)), mask.flip((-2,))
        level = torch.rand((len(image), 1, 1, 1)) * .2 + .9
        image = (image * level).clamp(0, 1)
        optimizer.zero_grad(set_to_none=True)
        loss = loss_fn(model(image), mask)
        loss.backward()
        optimizer.step()
        loss_sum += float(loss.detach()) * len(image)
    return loss_sum / len(loader.dataset)


@torch.inference_mode()
def public_dice(model, loader):
    model.eval()
    values = []
    for image, mask in loader:
        segmentation = model(image) > 0
        common = 2 * (segmentation * mask).sum((2, 3))
        values.extend(((common + 1e-6) / (segmentation.sum((2, 3)) + mask.sum((2, 3)) + 1e-6)).flatten().tolist())
    return np.mean(values)


def pretrain(model, source, epochs, path):
    train, val = public_data(source)
    loader = DataLoader(train, batch_size=12, shuffle=True)
    validation = DataLoader(val, batch_size=12)
    optimizer = torch.optim.AdamW(model.parameters(), lr=.002)
    best = -1
    for epoch in range(1, epochs + 1):
        loss = train_epoch(model, loader, optimizer)
        dice = public_dice(model, validation)
        if dice > best:
            best = dice
            torch.save(model.state_dict(), path)
        print(f"ISIC {epoch}/{epochs} | perte {loss:.3f} | Dice validation {dice:.3f}", flush=True)


def fine_tune(model, examples, size, epochs, path, log=True):
    groups = [row["grain"] for row, *_ in examples]
    weights = [1 / groups.count(group) for group in groups]
    loader = DataLoader(training_data(examples, size), batch_size=5,
                        sampler=WeightedRandomSampler(weights, len(examples)))
    optimizer = torch.optim.AdamW(model.parameters(), lr=.0006)
    for epoch in range(1, epochs + 1):
        loss = train_epoch(model, loader, optimizer)
        if log:
            print(f"Adaptation {epoch}/{epochs} | perte {loss:.3f}", flush=True)
    torch.save(model.state_dict(), path)


def export_onnx(model, size, path):
    model.eval()
    torch.onnx.export(model, torch.zeros((1, 3, size, size)), str(path),
                      input_names=["image"], output_names=["logits"], opset_version=17, dynamo=False)


def panel(rgb, mask):
    frame = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGRA)
    if mask is not None:
        contours, _ = cv2.findContours(mask.astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        cv2.drawContours(frame, contours, -1, (110, 251, 103, 255), 2)
    return image_url(frame)


def compare(model, examples, output, size, dataset, holdout):
    import onnxruntime as ort

    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    sessions = {}
    for label in ("initial", "adapte"):
        model.load_state_dict(torch.load(output / f"{label}.pth", map_location="cpu", weights_only=True))
        path = output / f"unet-{label}.onnx"
        export_onnx(model, size, path)
        sessions[label] = ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])
        image = np.zeros((1, 3, size, size), np.float32)
        expected = model(torch.from_numpy(image)).detach().numpy()
        np.testing.assert_allclose(sessions[label].run(None, {"image": image})[0], expected, atol=1e-4, rtol=1e-4)

    rows, views = [], []
    for ident, (row, rgb, reference, field) in examples.items():
        if row["grain"] not in holdout:
            continue
        sam = alpha(row["proposals"]["sam"], reference.shape) & field
        view = {"capture": ident, "photo": panel(rgb, None), "reference": panel(rgb, reference),
                "sam": panel(rgb, sam), "split": "Grain réservé au test"}
        metrics = {"capture": ident, "grain": row["grain"], "sam_dice": dice(sam, reference)}
        for key, label in (("candidate", "initial"), ("adapted", "adapte")):
            start = perf_counter()
            image = resize(rgb, size).astype(np.float32).transpose(2, 0, 1)[None].copy() / 255
            scores = sessions[label].run(None, {"image": image})[0][0, 0]
            mask = (cv2.resize(scores, reference.shape[::-1], interpolation=cv2.INTER_LINEAR) > 0) & field
            metrics[f"{label}_ms"] = round((perf_counter() - start) * 1000, 2)
            metrics[f"{label}_dice"] = dice(mask, reference)
            view[key] = panel(rgb, mask)
        rows.append(metrics)
        views.append(view)
    with (output / "mesures.csv").open("w", newline="", encoding="utf-8") as file:
        writer = csv.DictWriter(file, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    identifier = hashlib.sha256((dataset + json.dumps(views)).encode()).hexdigest()[:16]
    data = {"id": identifier, "comparison": "unet", "captures": views}
    template = (HERE / "review_template.html").read_text(encoding="utf-8")
    report = template.replace('<script src="review-data.js"></script>',
                              "<script>window.reviewData = " + json.dumps(data) + ";</script>")
    (output / "revue-unet.html").write_text(report, encoding="utf-8")
    for key in ("initial_dice", "adapte_dice", "sam_dice", "initial_ms", "adapte_ms"):
        print(f"{key}: {np.median([row[key] for row in rows]):.4f}", flush=True)


def dice(prediction, reference):
    return 2 * np.count_nonzero(prediction & reference) / (np.count_nonzero(prediction) + np.count_nonzero(reference))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("isic", type=Path)
    parser.add_argument("html", type=Path)
    parser.add_argument("annotations", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--holdout", type=int, nargs="+", required=True, help="IDs des grains réservés au test")
    parser.add_argument("--epochs", type=int, default=8)
    parser.add_argument("--adapt-epochs", type=int, default=16)
    parser.add_argument("--size", type=int, default=192, choices=[128, 192, 256])
    parser.add_argument("--initial", type=Path, help="Poids SmallUNet déjà préentraînés sur ISIC.")
    args = parser.parse_args()
    torch.set_num_threads(4)
    torch.manual_seed(23)
    cv2.setNumThreads(2)
    args.output.mkdir(parents=True, exist_ok=True)
    dataset, examples = local_data(args.html, args.annotations)
    heldout = set(args.holdout)
    grain_ids = {row["grain"] for row, *_ in examples.values()}
    training = [item for item in examples.values() if item[0]["grain"] not in heldout]
    if not heldout.issubset(grain_ids) or not training:
        raise ValueError("Les groupes de test et d’entraînement doivent comporter des grains annotés.")
    print(f"{len(training)} photos adaptation, {len(examples)-len(training)} photos test, grains test {sorted(heldout)}", flush=True)

    model = SmallUNet()
    initial = args.output / "initial.pth"
    if args.initial:
        model.load_state_dict(torch.load(args.initial, map_location="cpu", weights_only=True))
        torch.save(model.state_dict(), initial)
    else:
        pretrain(model, args.isic, args.epochs, initial)
    model.load_state_dict(torch.load(initial, map_location="cpu", weights_only=True))
    fine_tune(model, training, args.size, args.adapt_epochs, args.output / "adapte.pth")
    compare(model, examples, args.output, args.size, dataset, heldout)


if __name__ == "__main__":
    main()
