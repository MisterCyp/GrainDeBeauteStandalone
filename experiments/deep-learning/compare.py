"""Compare les masques SAM 2.1 aux superpositions OpenCV déjà enregistrées."""

import argparse
import csv
import os
import sys
from pathlib import Path
from time import perf_counter

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageOps

HERE = Path(__file__).resolve().parent
MODEL = "facebook/sam2.1-hiera-tiny"
REVISION = "de431c4"
MANUAL_POINTS = {
    "2ac75a75": (350, 339),
    "2565fbf7": (388, 310),
    "c5df19d5": (356, 346),
    "dee4d045": (327, 334),
}


def load_rgba(path):
    with Image.open(path) as image:
        return np.array(image.convert("RGBA"))


def opencv_point(crop):
    """Choisit le pixel le plus éloigné du bord du noyau pigmenté."""
    from mole_logic import segment_mole_fixed_threshold

    bgr = cv2.cvtColor(crop, cv2.COLOR_RGBA2BGR)
    bgr[crop[..., 3] == 0] = 0
    for ratio in (0.75, 0.85):
        mask, contour = segment_mole_fixed_threshold(bgr, thresh_ratio=ratio)
        if contour is not None:
            component = np.zeros_like(mask)
            cv2.drawContours(component, [contour], -1, 255, cv2.FILLED)
            component = cv2.bitwise_and(component, mask)
            distances = cv2.distanceTransform(component, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
            _, _, _, point = cv2.minMaxLoc(distances)
            return point
    return None


def match_annotations(crops, annotated):
    """Les noms diffèrent. On apparie les pixels que le dessin ne modifie pas."""
    used = set()
    for path in crops:
        crop = load_rgba(path)
        visible = crop[..., 3] > 0
        candidates = sorted(
            (float(np.mean(np.all(crop[visible, :3] == img[visible, :3], axis=1))), name)
            for name, img in annotated.items()
            if img.shape == crop.shape and np.array_equal(img[..., 3], crop[..., 3])
        )
        if not candidates or candidates[-1][0] < 0.90:
            raise ValueError(f"Aucune annotation OpenCV correspondante pour {path.name}")
        score, name = candidates[-1]
        if name in used or (len(candidates) > 1 and score - candidates[-2][0] < 0.01):
            raise ValueError(f"Appariement ambigu pour {path.name}")
        used.add(name)
        yield path, crop, name, annotated[name]


def highlight(crop, mask, point):
    rgb = crop[..., :3].copy()
    contours, _ = cv2.findContours(mask.astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    cv2.drawContours(rgb, contours, -1, (0, 225, 255), 3)
    cv2.circle(rgb, point, 5, (255, 215, 0), -1)
    return Image.fromarray(np.dstack((rgb, crop[..., 3])))


def make_row(key, panels, anchor=None):
    row = Image.new("RGB", (880, 230), "#20252b")
    draw = ImageDraw.Draw(row)
    draw.text((8, 8), key, fill="white")
    for index, (title, panel) in enumerate(panels):
        x = index * 220 + 8
        draw.text((x, 24), title, fill="white")
        # Le zoom est uniquement visuel et utilise la même fenêtre pour les quatre panneaux.
        if anchor is not None:
            cx, cy = anchor
            panel = panel.crop((cx - 130, cy - 130, cx + 130, cy + 130))
        thumb = ImageOps.contain(panel, (190, 190))
        row.paste(thumb, (x, 38), thumb)
    return row


def save_sheet(path, rows):
    row_width, row_height = rows[0].size
    sheet = Image.new("RGB", (row_width, row_height * len(rows)))
    for index, row in enumerate(rows):
        sheet.paste(row, (0, index * row_height))
    sheet.save(path, quality=92)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--images", type=Path, default=HERE.parents[1] / "tests" / "images")
    parser.add_argument("--output", type=Path, default=HERE / "results")
    parser.add_argument("--only", action="append", help="Préfixe d'un crop (option répétable)")
    parser.add_argument("--opencv-point", action="store_true", help="Comparer le centre au point calculé par OpenCV")
    parser.add_argument("--model-dir", type=Path, help="Dossier contenant les poids et la configuration")
    parser.add_argument("--offline", action="store_true", help="Utiliser les poids déjà téléchargés")
    args = parser.parse_args()
    crops = sorted({path for prefix in (args.only or [""]) for path in args.images.glob(f"cropped_{prefix}*.png")})
    if not crops:
        parser.error(f"Aucun crop trouvé dans {args.images}")
    annotated = {path.name: load_rgba(path) for path in args.images.glob("analyzed_*.png")}
    pairs = list(match_annotations(crops, annotated))

    if args.opencv_point:
        sys.path.insert(0, str(HERE.parents[1] / "app" / "src" / "main" / "python"))

    os.environ.setdefault("HF_HOME", str(HERE / ".cache" / "huggingface"))
    os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")
    os.environ.setdefault("HF_HUB_DISABLE_XET", "1")
    import torch
    from transformers import Sam2Model, Sam2Processor

    device = "cuda" if torch.cuda.is_available() else "cpu"
    if device == "cpu":
        torch.set_num_threads(min(8, os.cpu_count() or 1))
    local_weights = HERE / ".cache" / "sam2.1-hiera-tiny"
    model_dir = args.model_dir
    if model_dir is None and (local_weights / "model.safetensors").is_file():
        model_dir = local_weights
    model_source = model_dir or MODEL
    revision = None if model_dir else REVISION
    processor = Sam2Processor.from_pretrained(model_source, revision=revision, local_files_only=args.offline)
    model = Sam2Model.from_pretrained(
        model_source, revision=revision, local_files_only=args.offline, use_safetensors=True
    ).to(device).eval()
    print(f"{MODEL} sur {device} | {len(pairs)} crops", flush=True)
    args.output.mkdir(parents=True, exist_ok=True)
    masks_dir = args.output / "masks"
    masks_dir.mkdir(exist_ok=True)
    rows = []
    zoomed_rows = []
    with (args.output / "mesures.csv").open("w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["crop", "opencv", "point", "x", "y", "score_sam", "surface_px", "part_visible", "temps_s"])
        for path, crop, cv_name, cv_image in pairs:
            key = path.stem.removeprefix("cropped_")[:8]
            height, width = crop.shape[:2]
            points = [("centre", (width // 2, height // 2))]
            if args.opencv_point:
                point = opencv_point(crop)
                if point is None:
                    writer.writerow([path.name, cv_name, "opencv_absent", "", "", "", "", "", ""])
                    print(f"{key} : aucun point OpenCV", flush=True)
                else:
                    points.append(("opencv", point))
            elif key in MANUAL_POINTS:
                points.append(("manuel", MANUAL_POINTS[key]))
            visible = crop[..., 3] > 0
            rgb = Image.new("RGB", (width, height), (0, 0, 0))
            rgb.paste(Image.fromarray(crop[..., :3]), mask=Image.fromarray(crop[..., 3]))
            panels = [("Crop", Image.fromarray(crop)), ("OpenCV", Image.fromarray(cv_image))]
            for label, (x, y) in points:
                start = perf_counter()
                inputs = processor(images=rgb, input_points=[[[[x, y]]]], input_labels=[[[1]]], return_tensors="pt")
                original_sizes = inputs.pop("original_sizes")
                with torch.inference_mode():
                    outputs = model(**inputs.to(device), multimask_output=True)
                scores = outputs.iou_scores[0, 0].cpu()
                best = int(scores.argmax())
                masks = processor.post_process_masks(outputs.pred_masks.cpu(), original_sizes)
                mask = masks[0][0, best].numpy().astype(bool) & visible
                elapsed = perf_counter() - start
                area = int(mask.sum())
                writer.writerow([path.name, cv_name, label, x, y, f"{scores[best]:.4f}", area,
                                 f"{area / visible.sum():.6f}", f"{elapsed:.3f}"])
                Image.fromarray(mask.astype(np.uint8) * 255).save(masks_dir / f"{key}_{label}.png")
                panels.append((f"SAM ({label})", highlight(crop, mask, (x, y))))
                print(f"{key} {label}: {area} px, {elapsed:.2f} s", flush=True)
            rows.append(make_row(key, panels))
            zoomed_rows.append(make_row(key, panels, points[-1][1]))
    save_sheet(args.output / "comparaison.jpg", rows)
    save_sheet(args.output / "comparaison_zoom.jpg", zoomed_rows)


if __name__ == "__main__":
    main()
