# graindebeaute_android_web/app/src/main/python/analysis_runner.py
import cv2
import json
import os
import sys
import traceback
import uuid
import numpy as np
from mole_logic import (
    detect_spacer_ring,
    segment_mole_smart,
    calculate_dimensions,
    calculate_max_dimension,
)

MARGIN = 30


def _make_tight_circle_png(img_bgr):
    """Applique un masque circulaire et rogne serré autour du contenu."""
    h, w = img_bgr.shape[:2]
    cx, cy = w // 2, h // 2
    r = min(w, h) // 2 - MARGIN
    r = max(r, 1)
    alpha = np.zeros((h, w), dtype=np.uint8)
    cv2.circle(alpha, (cx, cy), r, 255, -1)
    bgra = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2BGRA)
    bgra[:, :, 3] = alpha
    return bgra[cy - r:cy + r, cx - r:cx + r]


def tight_window(crop):
    h, w = crop.shape[:2]
    r = max(min(w, h) // 2 - MARGIN, 1)
    return slice(h // 2 - r, h // 2 + r), slice(w // 2 - r, w // 2 + r)


def _log(msg):
    print(f"[GrainAnalysis] {msg}", flush=True)


def run_analysis(image_path, output_dir):
    """
    Exécute le pipeline ABCDE complet sur une image.

    Paramètres:
        image_path (str): chemin absolu vers l'image JPEG source
        output_dir (str): dossier où sauvegarder les images résultats

    Retourne un dict avec:
        area_mm2, max_dimension_mm,
        method_used, analyzed_image_path, cropped_image_path, feature_vector (list[float])

    Lève ValueError si l'analyse échoue.
    """
    _log(f"START image_path={image_path!r} output_dir={output_dir!r}")

    crop, radius = load_capture_crop(image_path)
    mask, contour, method_name, _ = segment_mole_smart(crop)
    if mask is None or contour is None:
        raise ValueError("Échec de la segmentation du grain de beauté")
    return save_analysis(crop, radius, mask, contour, method_name, output_dir)


def load_capture_frame(image_path):
    img = cv2.imread(image_path)
    if img is None:
        _log(f"FAILED: cv2.imread returned None — fichier inexistant ou illisible")
        raise ValueError("Impossible de lire l'image : " + image_path)
    _log(f"imread OK shape={img.shape} dtype={img.dtype}")

    try:
        center, radius = detect_spacer_ring(img)
    except Exception:
        _log(f"EXCEPTION in detect_spacer_ring:\n{traceback.format_exc()}")
        raise
    _log(f"detect_spacer_ring → center={center} radius={radius}")
    if center is None or radius <= MARGIN:
        raise ValueError("Pièce 3D (spacer ring) non détectée dans l'image")

    x, y = center
    left, top = x - radius, y - radius
    crop = copy_native_square(img, left, top, 2 * radius)
    visible = np.zeros(crop.shape[:2], np.uint8)
    cv2.circle(visible, (radius, radius), radius - MARGIN, 255, -1)
    # L'embout peut toucher le bord de l'image. Le cadre et son origine restent fixes.
    _, target = native_slices(img.shape, left, top, 2 * radius)
    valid = np.zeros_like(visible)
    valid[target] = 255
    visible &= valid
    crop[visible == 0] = 0
    return crop, radius, visible, (left, top)


def load_capture_crop(image_path):
    crop, radius, _, _ = load_capture_frame(image_path)
    return crop, radius


def native_slices(shape, left, top, side):
    height, width = shape[:2]
    x0, x1 = max(0, left), min(width, left + side)
    y0, y1 = max(0, top), min(height, top + side)
    if x0 >= x1 or y0 >= y1:
        return None
    return (np.s_[y0:y1, x0:x1], np.s_[y0-top:y1-top, x0-left:x1-left])


def copy_native_square(image, left, top, side):
    square = np.zeros((side, side, *image.shape[2:]), dtype=image.dtype)
    slices = native_slices(image.shape, left, top, side)
    if slices is not None:
        source, target = slices
        square[target] = image[source]
    return square


def measure_preview(crop, radius, contour, visible=None):
    area_mm2 = calculate_dimensions(contour, radius)
    max_dim_mm, p1, p2 = calculate_max_dimension(contour, radius)
    vis = crop.copy()
    cv2.drawContours(vis, [contour], -1, (0, 255, 0), 2)
    if p1 is not None and p2 is not None:
        cv2.line(vis, p1, p2, (0, 0, 255), 2)
        cv2.circle(vis, p1, 4, (0, 0, 255), -1)
        cv2.circle(vis, p2, 4, (0, 0, 255), -1)
    return float(area_mm2), float(max_dim_mm), _display_crop(vis, visible)


def _display_crop(image, visible):
    if visible is None:
        return _make_tight_circle_png(image)
    window = tight_window(image)
    bgra = cv2.cvtColor(image[window], cv2.COLOR_BGR2BGRA)
    bgra[..., 3] = visible[window]
    bgra[bgra[..., 3] == 0] = 0
    return bgra


def save_analysis(crop, radius, mask, contour, method_name, output_dir, visible=None,
                  automatic_mask=None):
    os.makedirs(output_dir, exist_ok=True)
    area_mm2, max_dim_mm, vis_tight = measure_preview(crop, radius, contour, visible)
    # circularity, asymmetry et color_variation désactivés — non affichés dans l'app
    _log(f"métriques: area={area_mm2:.3f} max_dim={max_dim_mm:.3f}")

    metrics = {
        "area_mm2": area_mm2,
        "max_dimension_mm": max_dim_mm,
    }

    try:
        from matching_service_local import compute_feature_vector
        feature_vector = compute_feature_vector(crop, mask, metrics)
        _log(f"feature_vector OK len={len(feature_vector) if feature_vector is not None else 0}")
    except Exception:
        _log(f"EXCEPTION in compute_feature_vector (non bloquant):\n{traceback.format_exc()}")
        feature_vector = None

    analyzed_path = os.path.join(output_dir, "analyzed_" + uuid.uuid4().hex + ".png")
    if not cv2.imwrite(analyzed_path, vis_tight):
        raise OSError("Impossible d’enregistrer le détourage")

    # Image croppée
    cropped_image_path = None
    try:
        crop_tight = _display_crop(crop, visible)
        cropped_path = os.path.join(output_dir, "cropped_" + uuid.uuid4().hex + ".png")
        if cv2.imwrite(cropped_path, crop_tight):
            cropped_image_path = cropped_path
            _log(f"imwrite cropped OK path={cropped_path!r}")
        else:
            _log("imwrite cropped FAILED")
    except Exception:
        _log(f"EXCEPTION writing cropped image:\n{traceback.format_exc()}")

    final_mask_path = os.path.join(output_dir, "mask_final_" + uuid.uuid4().hex + ".png")
    if not cv2.imwrite(final_mask_path, mask.astype(np.uint8)):
        raise OSError("Impossible d’enregistrer le masque final")
    automatic_mask_path = None
    if automatic_mask is not None:
        automatic_mask_path = os.path.join(output_dir, "mask_auto_" + uuid.uuid4().hex + ".png")
        if not cv2.imwrite(automatic_mask_path, automatic_mask.astype(np.uint8)):
            raise OSError("Impossible d’enregistrer le masque automatique")

    result = {
        "area_mm2": float(area_mm2),
        "max_dimension_mm": float(max_dim_mm),
        "method_used": method_name,
        "analyzed_image_path": analyzed_path,
        "cropped_image_path": cropped_image_path,
        "feature_vector": feature_vector,
        "automatic_mask_path": automatic_mask_path,
        "final_mask_path": final_mask_path,
    }
    _log(f"SUCCESS — returning JSON results")
    return json.dumps(result)
