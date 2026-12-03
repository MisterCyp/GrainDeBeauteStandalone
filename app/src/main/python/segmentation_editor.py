import json

import cv2
import numpy as np

from analysis_runner import (
    _make_tight_circle_png, load_capture_crop, measure_preview, save_analysis, tight_window,
)
from mole_logic import segment_mole_smart


class SegmentationEditor:
    def __init__(self, original, preview_crop):
        self.crop, self.radius = load_capture_crop(original)
        self.window = tight_window(self.crop)
        self.image = _make_tight_circle_png(self.crop)
        self.visible = self.image[..., 3] > 0
        self.image[~self.visible] = 0
        if not cv2.imwrite(preview_crop, self.image):
            raise OSError("Impossible de préparer la photo")
        self.opencv = segment_mole_smart(self.crop)[:3]
        self.draft = None

    def automatic_point(self):
        height, width = self.visible.shape
        _, contour, _ = self.opencv
        if contour is not None:
            filled = np.zeros(self.crop.shape[:2], np.uint8)
            cv2.drawContours(filled, [contour], -1, 255, cv2.FILLED)
            inner = filled[self.window].copy()
            inner[~self.visible] = 0
            distance = cv2.distanceTransform(cv2.copyMakeBorder(inner, 1, 1, 1, 1, cv2.BORDER_CONSTANT),
                                             cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
            _, depth, _, (x, y) = cv2.minMaxLoc(distance)
            if depth > 0:
                return json.dumps([(x - 1 + .5) / width, (y - 1 + .5) / height])
        return "[0.5, 0.5]"

    def preview_opencv(self, destination):
        return self._preview(*self.opencv, destination)

    def preview_sam(self, mask_path, fx, fy, destination):
        png = cv2.imread(mask_path, cv2.IMREAD_UNCHANGED)
        if png is None or png.shape != self.image.shape:
            raise ValueError("Le masque SAM ne correspond pas à la photo.")
        active = (png[..., 3] > 0) & self.visible
        x = min(int(fx * active.shape[1]), active.shape[1] - 1)
        y = min(int(fy * active.shape[0]), active.shape[0] - 1)
        _, labels = cv2.connectedComponents(active.astype(np.uint8))
        target = labels[y, x]
        if target == 0:
            raise ValueError("Place le point à l’intérieur du grain, puis réessaie.")
        component = labels == target
        if component.sum() >= .95 * self.visible.sum():
            raise ValueError("SAM a sélectionné presque toute la photo. Déplace le point sur le grain.")
        mask = np.zeros(self.crop.shape[:2], np.uint8)
        mask[self.window] = component.astype(np.uint8) * 255
        contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        return self._preview(mask, max(contours, key=cv2.contourArea), "SAM", destination)

    def _preview(self, mask, contour, method, destination):
        self.draft = None
        if mask is None or contour is None or cv2.contourArea(contour) <= 0:
            raise ValueError("Aucun contour utilisable. Essaie SAM et place le point sur le grain.")
        area, diameter, image = measure_preview(self.crop, self.radius, contour)
        if not cv2.imwrite(destination, image):
            raise OSError("Impossible d’afficher l’aperçu.")
        self.draft = mask, contour, method
        return json.dumps({"area": area, "diameter": diameter})

    def save(self, output_dir):
        if self.draft is None:
            raise ValueError("Calcule un détourage avant de l’enregistrer.")
        return save_analysis(self.crop, self.radius, *self.draft, output_dir)
