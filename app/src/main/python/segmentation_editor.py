import json

import cv2
import numpy as np

from analysis_runner import (
    _make_tight_circle_png, load_capture_crop, measure_preview, save_analysis, tight_window,
)
from mole_logic import _apply_robust_smoothing, segment_mole_fixed_threshold, segment_mole_smart

MASK_SIZE = 256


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
            inner = self._visible_contour(contour)
            border = self.visible & (cv2.erode(self.visible.astype(np.uint8),
                                               np.ones((7, 7), np.uint8)) == 0)
            if np.any(inner[border]):
                # Un noyau compact est plus fiable si le contour final a
                # débordé jusqu’au bord et couvre une zone beaucoup plus vaste.
                _, core = segment_mole_fixed_threshold(self.crop)
                if core is not None and 0 < 8 * cv2.contourArea(core) < cv2.contourArea(contour):
                    alternative = self._visible_contour(core)
                    if np.any(alternative) and not np.any(alternative[border]):
                        inner = alternative
            distance = cv2.distanceTransform(cv2.copyMakeBorder(inner, 1, 1, 1, 1, cv2.BORDER_CONSTANT),
                                             cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
            _, depth, _, (x, y) = cv2.minMaxLoc(distance)
            if depth > 0:
                return json.dumps([(x - 1 + .5) / width, (y - 1 + .5) / height])
        return "[0.5, 0.5]"

    def _visible_contour(self, contour):
        filled = np.zeros(self.crop.shape[:2], np.uint8)
        cv2.drawContours(filled, [contour], -1, 255, cv2.FILLED)
        inner = filled[self.window].copy()
        inner[~self.visible] = 0
        return inner

    def preview_opencv(self, destination):
        return self._preview(*self.opencv, destination)

    def preview_sam(self, logits_path, fx, fy, destination):
        logits = np.fromfile(logits_path, dtype="<f4")
        if logits.size != MASK_SIZE * MASK_SIZE:
            raise ValueError("Le résultat SAM est incomplet.")
        height, width = self.visible.shape
        scores = cv2.resize(logits.reshape(MASK_SIZE, MASK_SIZE), (width, height), interpolation=cv2.INTER_LINEAR)
        active = (scores > 0) & self.visible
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
        allowed = np.zeros(mask.shape, bool)
        allowed[self.window] = self.visible
        smoothed, contour = _apply_robust_smoothing(mask, visible=allowed)
        if contour is not None and cv2.contourArea(contour) > 0:
            return self._preview(smoothed, contour, "SAM", destination)
        # Le lissage peut effacer un très petit masque.
        contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        contour = max(contours, key=cv2.contourArea)
        if cv2.contourArea(contour) <= 0:
            raise ValueError("Aucun contour utilisable. Place le point sur le grain, puis réessaie.")
        return self._preview(mask, contour, "SAM", destination)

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
