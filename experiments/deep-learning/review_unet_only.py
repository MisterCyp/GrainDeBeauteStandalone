"""Revue locale du contour et du point produits par le U-Net de SAM Lab."""

import argparse
import base64
import json
from pathlib import Path, PurePosixPath
import shutil
import sys
import tempfile
import zipfile

import cv2
import numpy as np
import onnxruntime as ort

from evaluate_opencv import HERE, image_url, read_captures

sys.path.insert(0, str(HERE.parent / "android-sam" / "src" / "main" / "python"))
from lab_crop import prepare

SIZE = 192


def interior_point(region):
    # Même distance de chanfrein et même ordre de départage que dans SAM Lab.
    distance = np.pad(region.astype(np.int32) * 10000, 1)
    for y, row in enumerate(region, start=1):
        for x in np.flatnonzero(row) + 1:
            distance[y, x] = min(distance[y, x - 1] + 10, distance[y - 1, x] + 10,
                                 distance[y - 1, x - 1] + 14, distance[y - 1, x + 1] + 14)
    for y in range(region.shape[0], 0, -1):
        for x in np.flatnonzero(region[y - 1])[::-1] + 1:
            distance[y, x] = min(distance[y, x], distance[y, x + 1] + 10, distance[y + 1, x] + 10,
                                 distance[y + 1, x - 1] + 14, distance[y + 1, x + 1] + 14)
    core = distance[1:-1, 1:-1]
    y, x = np.argwhere(core == core.max())[-1]
    return [(x.item() + .5) / SIZE, (y.item() + .5) / SIZE]


def predict(session, crop):
    small = cv2.resize(crop, (SIZE, SIZE), interpolation=cv2.INTER_LINEAR)
    rgb = cv2.cvtColor(small, cv2.COLOR_BGRA2RGB)
    tensor = rgb.astype(np.float32).transpose(2, 0, 1)[None].copy() / 255
    logits = session.run(["logits"], {"image": tensor})[0][0, 0]
    foreground = (logits > 0) & (small[..., 3] >= 128)
    count, labels, stats, _ = cv2.connectedComponentsWithStatsWithAlgorithm(
        foreground.astype(np.uint8), 8, cv2.CV_32S, cv2.CCL_WU
    )
    if count == 1:
        return None, None
    region = labels == 1 + np.argmax(stats[1:, cv2.CC_STAT_AREA])
    kernel = cv2.getStructuringElement(cv2.MORPH_CROSS, (3, 3))
    inner = cv2.erode(region.astype(np.uint8), kernel, borderType=cv2.BORDER_CONSTANT, borderValue=0)
    outline = np.zeros((*region.shape, 4), dtype=np.uint8)
    outline[region & (inner == 0)] = (49, 143, 255, 255)
    ok, encoded = cv2.imencode(".png", outline)
    if not ok:
        raise ValueError("Impossible d’encoder le contour U-Net.")
    return interior_point(region), "data:image/png;base64," + base64.b64encode(encoded).decode("ascii")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backup", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--model", type=Path,
                        default=HERE.parent / "android-sam" / "src" / "main" / "assets" / "unet-adapte.onnx")
    args = parser.parse_args()
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    session = ort.InferenceSession(str(args.model), options, providers=["CPUExecutionProvider"])
    cv2.setNumThreads(2)
    rows = []
    with zipfile.ZipFile(args.backup) as backup, tempfile.TemporaryDirectory() as output:
        work = Path(output)
        captures = read_captures(backup, work)
        for index, (ident, _, original, _) in enumerate(captures, start=1):
            source = work / PurePosixPath(original).name
            with backup.open("images/" + source.name) as stream, source.open("wb") as target:
                shutil.copyfileobj(stream, target)
            path = work / "crop.png"
            info = json.loads(prepare(str(source), str(path)))
            crop = cv2.imread(str(path), cv2.IMREAD_UNCHANGED)
            point, outline = predict(session, crop)
            rows.append({"capture": ident, "photo": image_url(crop), "point": point, "outline": outline,
                         "crop": info["ring"], "width": crop.shape[1], "height": crop.shape[0]})
            print(f"{index}/{len(captures)} · capture {ident}", flush=True)
    if not rows:
        raise ValueError("Aucune capture analysée dans la sauvegarde.")
    template = (HERE / "unet_only_template.html").read_text(encoding="utf-8")
    report = template.replace("/* DATA */", "const captures = " + json.dumps(rows) + ";", 1)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(report, encoding="utf-8")
    print(args.output)


if __name__ == "__main__":
    main()
