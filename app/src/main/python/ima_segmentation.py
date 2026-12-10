"""Post-traitement de production du réseau IMA++ (EXP013 v2)."""

import cv2
import numpy as np

DEFAULT_THRESHOLD = 0.65
MIN_THRESHOLD = 0.025
MAX_THRESHOLD = 0.99
MODEL_VERSION = "ima-plusplus-exp006-008-epoch29-200993-fp32"
POSTPROCESS_VERSION = "exp013-v2-bilinear-center-weighted-v1"


def resize_probabilities(probabilities, native_shape):
    values = np.asarray(probabilities, dtype=np.float32)
    if values.shape != (192, 192):
        raise ValueError("La carte IMA++ doit mesurer 192 x 192.")
    height, width = native_shape[:2]
    return cv2.resize(values, (width, height), interpolation=cv2.INTER_LINEAR)


def _components(probabilities, threshold, visible):
    active = ((probabilities >= threshold) & visible).astype(np.uint8)
    count, labels, stats, centroids = cv2.connectedComponentsWithStats(active, connectivity=8)
    height, width = active.shape
    center = np.array([(width - 1) / 2.0, (height - 1) / 2.0])
    radius = max(min(width, height) / 2.0, 1.0)
    result = []
    for label in range(1, count):
        component = labels == label
        mass = float(probabilities[component].sum())
        distance = float(np.linalg.norm(centroids[label] - center) / radius)
        result.append({
            "mask": component,
            "score": mass * float(np.exp(-2.0 * distance * distance)),
            "area": int(stats[label, cv2.CC_STAT_AREA]),
        })
    return result


def select_component(probabilities, threshold=DEFAULT_THRESHOLD, visible=None, anchor=None):
    """Sélectionne center_weighted, ou la composante ancrée par l'utilisateur."""
    probabilities = np.asarray(probabilities, dtype=np.float32)
    visible = np.ones(probabilities.shape, dtype=bool) if visible is None else np.asarray(visible, dtype=bool)
    if probabilities.shape != visible.shape:
        raise ValueError("La carte IMA++ et le champ valide doivent avoir la même taille.")
    threshold = float(np.clip(threshold, MIN_THRESHOLD, MAX_THRESHOLD))
    if anchor is None:
        candidates = _components(probabilities, threshold, visible)
        return (max(candidates, key=lambda item: item["score"])["mask"]
                if candidates else None), threshold

    x = int(np.clip(round(anchor[0]), 0, probabilities.shape[1] - 1))
    y = int(np.clip(round(anchor[1]), 0, probabilities.shape[0] - 1))
    thresholds = [threshold]
    candidate = threshold - 0.025
    while candidate >= MIN_THRESHOLD - 1e-6:
        thresholds.append(max(MIN_THRESHOLD, candidate))
        candidate -= 0.025
    nearest = None
    max_distance = max(12.0, 0.12 * min(probabilities.shape))
    for current in thresholds:
        candidates = _components(probabilities, current, visible)
        for component in candidates:
            if component["mask"][y, x]:
                return component["mask"], current
        for component in candidates:
            ys, xs = np.nonzero(component["mask"])
            if xs.size == 0:
                continue
            distance = float(np.sqrt(np.min((xs - x) ** 2 + (ys - y) ** 2)))
            rank = (distance, -component["score"], -current)
            if distance <= max_distance and (nearest is None or rank < nearest[0]):
                nearest = rank, component["mask"], current
    return (nearest[1], nearest[2]) if nearest is not None else (None, threshold)


def largest_contour(mask):
    contours, _ = cv2.findContours(mask.astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    return max(contours, key=cv2.contourArea) if contours else None


def paint_stroke(mask, points, radius, add, visible):
    """Applique un trait natif, borné au champ circulaire valide."""
    result = np.asarray(mask, dtype=np.uint8).copy()
    value = 1 if add else 0
    radius = max(1, int(round(radius)))
    points = [(int(x), int(y)) for x, y in points]
    for first, second in zip(points, points[1:]):
        cv2.line(result, first, second, value, 2 * radius, cv2.LINE_8)
    for point in (points if len(points) == 1 else [points[0], points[-1]] if points else []):
        cv2.circle(result, point, radius, value, cv2.FILLED)
    result[~np.asarray(visible, dtype=bool)] = 0
    return result
