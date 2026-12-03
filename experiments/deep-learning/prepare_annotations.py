"""Prépare une page locale pour dessiner et valider les masques de référence."""

import argparse
import base64
import hashlib
import json
from pathlib import Path, PurePosixPath
import shutil
import tempfile
import zipfile

import cv2
import numpy as np

from evaluate_opencv import HERE, SamReview, image_url, read_captures
from segmentation_editor import SegmentationEditor


def mask_url(mask):
    rgba = np.full((*mask.shape, 4), 255, np.uint8)
    rgba[..., 3] = mask
    ok, encoded = cv2.imencode(".png", rgba)
    if not ok:
        raise ValueError("Impossible d’encoder le masque.")
    return "data:image/png;base64," + base64.b64encode(encoded).decode("ascii")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backup", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--captures", type=int, nargs="+", help="Identifiants des captures à annoter.")
    args = parser.parse_args()
    cv2.setNumThreads(2)
    with args.backup.open("rb") as source:
        backup_id = hashlib.file_digest(source, "sha256").hexdigest()

    sam = SamReview(HERE.parents[1] / "app" / "src" / "main" / "assets")
    rows = []
    with zipfile.ZipFile(args.backup) as backup, tempfile.TemporaryDirectory() as output:
        work = Path(output)
        captures = read_captures(backup, work)
        if args.captures:
            by_id = {capture[0]: capture for capture in captures}
            missing = set(args.captures) - by_id.keys()
            if missing:
                raise ValueError(f"Captures absentes de la sauvegarde : {sorted(missing)}")
            captures = [by_id[ident] for ident in dict.fromkeys(args.captures)]
        for index, (ident, grain, original, _) in enumerate(captures, start=1):
            source = work / PurePosixPath(original).name
            with backup.open("images/" + source.name) as stream, source.open("wb") as target:
                shutil.copyfileobj(stream, target)
            editor = SegmentationEditor(str(source), str(work / "crop.png"))
            height, width = editor.visible.shape
            row = {
                "id": ident, "grain": grain, "width": width, "height": height,
                "image": image_url(editor.image), "field": mask_url(editor.visible.astype(np.uint8) * 255),
                "proposals": {},
            }
            if editor.opencv[1] is not None:
                row["proposals"]["opencv"] = mask_url(editor._visible_contour(editor.opencv[1]))
            _, area, _ = sam.preview(editor, work)
            if area is not None:
                row["proposals"]["sam"] = mask_url(editor._visible_contour(editor.draft[1]))
            rows.append(row)
            print(f"{index}/{len(captures)} · capture {ident}", flush=True)

    if not rows:
        raise ValueError("Aucune capture analysée dans la sauvegarde.")
    dataset = {"dataset": backup_id, "captures": rows}
    template = (HERE / "annotation_template.html").read_text(encoding="utf-8")
    html = template.replace("/* DATA */", "const dataset = " + json.dumps(dataset) + ";", 1)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(html, encoding="utf-8")
    print(args.output)


if __name__ == "__main__":
    main()
