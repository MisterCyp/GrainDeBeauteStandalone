"""Exporte EXP006 V3 en ONNX FP32 et produit le jeu de parité Android.

Le script échoue si le checkpoint n'est pas celui attendu. Il compare ensuite les probabilités
PyTorch et ONNX Runtime, puis écrit une image BGRA native et ses sorties de référence dans les
assets du test instrumenté à partir du PNG fourni.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path

import cv2
import numpy as np
import onnx
import onnxruntime as ort
import torch

from optimise_localisation_exp007 import components
from train_localisation_v3 import SIZE, UNet


EXPECTED_EPOCH = 29
EXPECTED_PARAMETERS = 200_993
THRESHOLD = 0.025
FACTOR = 2.0


def preprocess(raw):
    bgr = raw[..., :3].copy()
    bgr[raw[..., 3] < 128] = 0
    rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    resized = cv2.resize(rgb, (SIZE, SIZE), interpolation=cv2.INTER_AREA)
    return np.ascontiguousarray(resized.transpose(2, 0, 1)[None]).astype(np.float32) / 255


def reference_selection(probability, native_size):
    selected = components(probability, THRESHOLD).get("center_weighted")
    if selected is None:
        return {"detected": False}
    labels, stats, component = selected
    x, y, width, height, area = map(int, stats[component])
    side = math.ceil(FACTOR * max(width, height))
    left = math.floor(x + width / 2 - side / 2)
    top = math.floor(y + height / 2 - side / 2)
    scale = native_size / SIZE
    native_left = math.floor(left * scale)
    native_top = math.floor(top * scale)
    native_side = max(math.ceil((left + side) * scale) - native_left,
                      math.ceil((top + side) * scale) - native_top)
    chosen = labels == component
    mass = float(probability[chosen].sum())
    coordinates_y, coordinates_x = np.where(chosen)
    centroid_y, centroid_x = coordinates_y.mean(), coordinates_x.mean()
    distance = float(np.hypot(centroid_x - 95.5, centroid_y - 95.5) / 96)
    return {
        "detected": True,
        "component": {"x": x, "y": y, "width": width, "height": height,
                      "area": area, "mass": mass, "distance": distance,
                      "score": mass * math.exp(-2 * distance ** 2)},
        "model_crop": {"left": left, "top": top, "side": side},
        "native_crop": {"left": native_left, "top": native_top, "side": native_side},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    here = Path(__file__).resolve().parent
    test_assets = here.parent.parent / "experiments/android-sam/src/androidTest/assets"
    parser.add_argument("--checkpoint", type=Path, default=here / "localisation_training_v2/best.pt")
    parser.add_argument("--input", type=Path, default=test_assets / "ima-localisation-input.png")
    parser.add_argument("--onnx", type=Path,
                        default=here.parent.parent / "experiments/android-sam/src/main/assets/ima-plusplus-localisation-192.onnx")
    parser.add_argument("--fixtures", type=Path,
                        default=test_assets)
    args = parser.parse_args()

    raw = cv2.imread(str(args.input), cv2.IMREAD_UNCHANGED)
    if raw is None or raw.dtype != np.uint8 or raw.ndim != 3 or raw.shape[2] != 4 or raw.shape[0] != raw.shape[1]:
        raise ValueError(f"PNG BGRA carré attendu : {args.input}")

    checkpoint = torch.load(args.checkpoint, map_location="cpu", weights_only=True)
    model = UNet().eval()
    model.load_state_dict(checkpoint["model"])
    parameters = sum(parameter.numel() for parameter in model.parameters())
    if checkpoint.get("epoch") != EXPECTED_EPOCH or parameters != EXPECTED_PARAMETERS:
        raise ValueError(f"Checkpoint inattendu: epoch={checkpoint.get('epoch')}, paramètres={parameters}")

    args.onnx.parent.mkdir(parents=True, exist_ok=True)
    example = torch.zeros((1, 3, SIZE, SIZE), dtype=torch.float32)
    torch.onnx.export(model, example, args.onnx, input_names=["image"], output_names=["logits"],
                      opset_version=17, do_constant_folding=True, dynamo=False)
    exported = onnx.load(args.onnx)
    onnx.checker.check_model(exported)
    input_shape = [dimension.dim_value for dimension in exported.graph.input[0].type.tensor_type.shape.dim]
    output_shape = [dimension.dim_value for dimension in exported.graph.output[0].type.tensor_type.shape.dim]
    if input_shape != [1, 3, SIZE, SIZE] or output_shape != [1, 1, SIZE, SIZE]:
        raise ValueError(f"Formes ONNX inattendues: {input_shape} -> {output_shape}")

    tensor = preprocess(raw)
    with torch.inference_mode():
        torch_logits = model(torch.from_numpy(tensor)).numpy()
    session = ort.InferenceSession(str(args.onnx), providers=["CPUExecutionProvider"])
    onnx_logits = session.run(["logits"], {"image": tensor})[0]
    probability = 1 / (1 + np.exp(-torch_logits[0, 0].astype(np.float64)))
    onnx_probability = 1 / (1 + np.exp(-onnx_logits[0, 0].astype(np.float64)))
    maximum_error = float(np.max(np.abs(probability - onnx_probability)))
    if maximum_error > 1e-5:
        raise ValueError(f"Parité PyTorch/ONNX insuffisante: erreur max {maximum_error}")
    pytorch_selection = reference_selection(probability, raw.shape[0])
    onnx_selection = reference_selection(onnx_probability, raw.shape[0])
    if pytorch_selection["detected"] != onnx_selection["detected"]:
        raise ValueError("La détection ONNX diffère de la détection PyTorch")
    if pytorch_selection["detected"]:
        discrete = ("x", "y", "width", "height", "area")
        if any(pytorch_selection["component"][name] != onnx_selection["component"][name]
               for name in discrete):
            raise ValueError("La composante ONNX diffère de la composante PyTorch")
        for key in ("model_crop", "native_crop"):
            if pytorch_selection[key] != onnx_selection[key]:
                raise ValueError(f"Le recadrage ONNX diffère pour {key}")

    args.fixtures.mkdir(parents=True, exist_ok=True)
    tensor.astype("<f4").tofile(args.fixtures / "ima-localisation-preprocessed.f32")
    probability.astype("<f4").tofile(args.fixtures / "ima-localisation-probabilities.f32")
    report = {
        "checkpoint_epoch": checkpoint["epoch"],
        "parameter_count": parameters,
        "model_sha256": hashlib.sha256(args.onnx.read_bytes()).hexdigest(),
        "input_shape": input_shape,
        "output_shape": output_shape,
        "threshold": THRESHOLD,
        "crop_factor": FACTOR,
        "pytorch_onnx_max_probability_error": maximum_error,
        "pytorch_onnx_selection_match": True,
        **pytorch_selection,
    }
    (args.fixtures / "ima-localisation-expected.json").write_text(
        json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
