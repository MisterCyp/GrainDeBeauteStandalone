import json

import cv2
import numpy as np

from mole_logic import (
    detect_spacer_ring, mask_and_crop_spacer, segment_mole_fixed_threshold, segment_mole_smart,
)


def tight_bounds(center, radius, width, height):
    x, y = center
    r = radius - 30
    return max(x - r, 0), max(y - r, 0), min(x + r, width), min(y + r, height)


def prepare(original, destination):
    image = cv2.imread(original)
    if image is None:
        raise ValueError("Photo illisible")
    center, radius = detect_spacer_ring(image)
    h, w = image.shape[:2]
    if center is not None and radius > 30:
        x, y = center
        r = radius - 30
        left, top, right, bottom = tight_bounds(center, radius, w, h)
        img = image[top:bottom, left:right].copy()
        alpha = np.zeros(img.shape[:2], np.uint8)
        cv2.circle(alpha, (x - left, y - top), r, 255, -1)
    else:
        scale = min(1.0, 1024 / max(h, w))
        img = cv2.resize(image, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
        alpha = np.full(img.shape[:2], 255, np.uint8)
    img[alpha == 0] = 0
    if not cv2.imwrite(destination, np.dstack((img, alpha))):
        raise OSError("Impossible d’enregistrer le crop")

    point = None
    for ratio in (0.75, 0.85):
        mask, contour = segment_mole_fixed_threshold(img, thresh_ratio=ratio)
        if contour is not None:
            component = np.zeros_like(mask)
            cv2.drawContours(component, [contour], -1, 255, cv2.FILLED)
            component &= mask
            distances = cv2.distanceTransform(component, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
            point = cv2.minMaxLoc(distances)[3]
            break
    return json.dumps({"ring": center is not None and radius > 30, "point": point})


def opencv_outline(original, crop_path, destination, has_ring):
    crop = cv2.imread(crop_path, cv2.IMREAD_UNCHANGED)
    if crop is None:
        raise ValueError("Crop illisible")
    if has_ring:
        image = cv2.imread(original)
        if image is None:
            raise ValueError("Photo illisible")
        center, radius = detect_spacer_ring(image)
        if center is None or radius <= 30:
            return False
        # L'application segmente la zone masquée avant de rogner le PNG.
        source = mask_and_crop_spacer(image, center, radius)
        h, w = image.shape[:2]
        left, top, right, bottom = tight_bounds(center, radius, w, h)
        x, y = center
        shift_x, shift_y = max(x - radius, 0), max(y - radius, 0)
    else:
        source = cv2.cvtColor(crop, cv2.COLOR_BGRA2BGR)
        left, top = 0, 0
        bottom, right = source.shape[:2]
        shift_x, shift_y = 0, 0

    _, contour, _, _ = segment_mole_smart(source)
    if contour is None:
        return False
    overlay = np.zeros((*source.shape[:2], 4), np.uint8)
    cv2.drawContours(overlay, [contour], -1, (0, 255, 0, 255), 3)
    overlay = overlay[top - shift_y:bottom - shift_y, left - shift_x:right - shift_x]
    if overlay.shape != crop.shape:
        raise ValueError("Le contour OpenCV n’est pas aligné sur le crop")
    overlay[crop[..., 3] == 0] = 0
    if not cv2.imwrite(destination, overlay):
        raise OSError("Impossible d’enregistrer le contour OpenCV")
    return True
