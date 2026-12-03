"""Compare OpenCV et SAM sur une sauvegarde locale, sans l’importer dans l’appli."""

import argparse
import base64
import csv
import hashlib
import json
from pathlib import Path, PurePosixPath
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import zipfile

import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image, ImageDraw

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "app" / "src" / "main" / "python"))
from analysis_runner import _make_tight_circle_png
from mole_logic import (
    calculate_dimensions, calculate_max_dimension,
    segment_mole_smart as current,
)
from opencv_variant import segment_mole_smart as candidate
from segmentation_editor import SegmentationEditor


def read_image(archive, path, mode=cv2.IMREAD_UNCHANGED):
    data = archive.read("images/" + PurePosixPath(path).name)
    return cv2.imdecode(np.frombuffer(data, np.uint8), mode)


def read_captures(archive, directory):
    database = directory / "archive.db"
    with archive.open("grainbeaute.db") as source, database.open("wb") as target:
        shutil.copyfileobj(source, target)
    connection = sqlite3.connect(database)
    try:
        return connection.execute(
            "SELECT id, moleId, imagePath, croppedImagePath "
            "FROM captures WHERE status = 'done' ORDER BY moleId, id"
        ).fetchall()
    finally:
        connection.close()


def make_panel(crop, contour):
    image = crop.copy()
    cv2.drawContours(image, [contour], -1, (0, 255, 0), 2)
    return _make_tight_circle_png(image)


def image_url(pixels):
    bgr = pixels[..., :3].copy()
    bgr[pixels[..., 3] == 0] = (16, 16, 16)
    ok, encoded = cv2.imencode(".webp", bgr, [cv2.IMWRITE_WEBP_QUALITY, 91])
    if not ok:
        raise ValueError("Impossible d’encoder une image pour la revue")
    return "data:image/webp;base64," + base64.b64encode(encoded).decode("ascii")


def sam_input(rgb):
    scaled = cv2.resize(rgb, (1024, 1024), interpolation=cv2.INTER_LINEAR).astype(np.float32) / 255
    mean = np.array([0.485, 0.456, 0.406], np.float32)
    std = np.array([0.229, 0.224, 0.225], np.float32)
    return ((scaled - mean) / std).transpose(2, 0, 1)[None].copy()


class SamReview:
    def __init__(self, models):
        options = ort.SessionOptions()
        options.intra_op_num_threads = 4
        self.encoder = ort.InferenceSession(str(models / "sam-encoder.onnx"), options,
                                            providers=["CPUExecutionProvider"])
        self.decoder = ort.InferenceSession(
            str(models / "sam-decoder.onnx"), options, providers=["CPUExecutionProvider"])

    def logits(self, rgb, x, y):
        tensor = sam_input(rgb)
        encoded = self.encoder.run(["image_embed", "high_res_0", "high_res_1"], {"image": tensor})
        inputs = dict(zip(("image_embed", "high_res_0", "high_res_1"), encoded))
        inputs["point_coords"] = np.array([[[x * 1024, y * 1024]]], np.float32)
        inputs["point_labels"] = np.array([[1]], np.int64)
        masks, scores = self.decoder.run(["mask_logits", "iou"], inputs)
        best = int(scores[0, 1:].argmax()) + 1
        return masks[0, best]

    def preview(self, editor, directory, point=None):
        height, width = editor.image.shape[:2]
        x, y = point if point is not None else json.loads(editor.automatic_point())
        rgb = cv2.cvtColor(editor.image, cv2.COLOR_BGRA2RGB)
        logits = directory / "sam.f32"
        self.logits(rgb, x, y).astype("<f4").tofile(logits)
        path = directory / "sam.png"
        try:
            data = json.loads(editor.preview_sam(str(logits), x, y, str(path)))
            panel = cv2.imread(str(path), cv2.IMREAD_UNCHANGED)
            error = None
        except ValueError as exc:
            data = {}
            panel = editor.image.copy()
            error = "Masque trop large" if "presque toute" in str(exc) else "Point ou contour à corriger"
        location = (min(int(x * width), width - 1), min(int(y * height), height - 1))
        cv2.circle(panel, location, 7, (0, 0, 0, 255), -1)
        cv2.circle(panel, location, 5, (0, 220, 255, 255), -1)
        panel[editor.image[..., 3] == 0] = 0
        return panel, data.get("area"), error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backup", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--reference", help="Révision Git de l’algorithme de référence")
    parser.add_argument("--sam-dir", type=Path, default=HERE.parents[1] / "app" / "src" / "main" / "assets")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    cv2.setNumThreads(2)
    reference = current
    if args.reference:
        original = subprocess.check_output(
            ["git", "show", f"{args.reference}:app/src/main/python/mole_logic.py"], cwd=HERE.parents[1],
        ).decode("utf-8")
        namespace = {"__name__": "opencv_reference"}
        exec(compile(original, "opencv_reference", "exec"), namespace)
        reference = namespace["segment_mole_smart"]
    sam_model = SamReview(args.sam_dir)
    rows = []
    with zipfile.ZipFile(args.backup) as archive, tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        captures = read_captures(archive, directory)
        for index, (ident, mole_id, image_path, crop_path) in enumerate(captures, start=1):
            original = directory / "original.jpg"
            with archive.open("images/" + PurePosixPath(image_path).name) as source, original.open("wb") as target:
                shutil.copyfileobj(source, target)
            editor = None
            try:
                editor = SegmentationEditor(str(original), str(directory / "crop.png"))
            except ValueError as exc:
                if "non détectée" not in str(exc):
                    raise
            photo = editor.image if editor is not None else read_image(archive, crop_path)
            crop = editor.crop if editor is not None else None
            radius = editor.radius if editor is not None else None
            started = perf_counter()
            result = candidate(crop) if crop is not None else (None, None, "NONE", 0)
            ms = (perf_counter() - started) * 1000 if crop is not None else None
            ref_area = ref_ms = None
            ref_contour = None
            if crop is not None:
                started = perf_counter()
                _, ref_contour, _, _ = reference(crop)
                ref_ms = (perf_counter() - started) * 1000
                if ref_contour is not None:
                    ref_area = calculate_dimensions(ref_contour, radius)
            _, contour, method, _ = result
            computed = make_panel(crop, contour) if contour is not None else photo
            before = make_panel(crop, ref_contour) if ref_contour is not None else photo
            area = calculate_dimensions(contour, radius) if contour is not None else None
            diameter = calculate_max_dimension(contour, radius)[0] if contour is not None else None
            started = perf_counter()
            sam_image, sam_area, sam_error = sam_model.preview(editor, directory) if editor is not None else (
                photo, None, "Embout non détecté")
            sam_ms = (perf_counter() - started) * 1000 if editor is not None else None
            rows.append((ident, mole_id, area, diameter, method, ref_area, ref_ms, ms, sam_area, sam_ms, sam_error,
                         photo, before, computed, sam_image))
            print(f"{index}/{len(captures)} : capture {ident}", flush=True)

    with (args.output / "mesures.csv").open("w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["capture", "grain", "surface_variante", "diametre_variante", "methode_variante",
                         "surface_reference", "ms_reference", "ms_variante", "surface_sam", "ms_sam", "erreur_sam"])
        writer.writerows(row[:11] for row in rows)

    tile = 128
    columns = 3
    block_width = tile * 4
    block_height = tile + 23
    sheet = Image.new("RGB", (columns * block_width, ((len(rows) + columns - 1) // columns) * block_height), "#20252b")
    draw = ImageDraw.Draw(sheet)
    for i, row in enumerate(rows):
        ident, mole_id, area = row[:3]
        images = row[11:]
        x, y = i % columns * block_width, i // columns * block_height
        comparison = f"{area:.1f}" if area is not None else "absent"
        draw.text((x + 4, y + 4), f"Capture {ident} / grain {mole_id} | Variante {comparison} mm2", fill="white")
        for j, pixels in enumerate(images):
            image = Image.fromarray(cv2.cvtColor(pixels, cv2.COLOR_BGRA2RGBA))
            image.thumbnail((tile, tile))
            sheet.paste(image, (x + j * tile, y + 23), image)
    sheet.save(args.output / "comparaison.jpg", quality=89)
    fingerprint = hashlib.sha256((HERE / "opencv_variant.py").read_bytes())
    with args.backup.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            fingerprint.update(chunk)
    if args.reference:
        fingerprint.update(args.reference.encode("utf-8"))
    review = {"id": fingerprint.hexdigest()[:16], "captures": []}
    for row in rows:
        ident, _, area, _, _, ref_area, _, _, sam_area, _, sam_error = row[:11]
        photo, ref_image, candidate_image, sam_image = row[11:]
        review["captures"].append({
            "capture": ident,
            "photo": image_url(photo),
            "reference": image_url(ref_image),
            "candidate": image_url(candidate_image),
            "sam": image_url(sam_image),
            "referenceArea": float(ref_area) if ref_area is not None else None,
            "candidateArea": float(area) if area is not None else None,
            "samArea": sam_area,
            "samError": sam_error,
        })
    template = (HERE / "review_template.html").read_text(encoding="utf-8")
    payload = "<script>window.reviewData = " + json.dumps(review) + ";</script>"
    report = template.replace('<script src="review-data.js"></script>', payload)
    (args.output / "revue-detourages.html").write_text(report, encoding="utf-8")
    print(f"{len(rows)} captures comparées : {args.output}")


if __name__ == "__main__":
    main()
