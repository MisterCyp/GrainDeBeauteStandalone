import json

import cv2
import numpy as np

from analysis_runner import (
    _display_crop, copy_native_square, load_capture_frame, measure_preview, native_slices,
    save_analysis, tight_window,
)
from mole_logic import (
    _apply_robust_smoothing, segment_mole_fixed_threshold, segment_mole_hysteresis,
    segment_mole_smart,
)

MASK_SIZE = 256


class SegmentationEditor:
    def __init__(self, original, preview_crop):
        self.crop, self.radius, self.field, self.frame_origin = load_capture_frame(original)
        self.window = tight_window(self.crop)
        self.image = _display_crop(self.crop, self.field)
        self.visible = self.image[..., 3] > 0
        if not cv2.imwrite(preview_crop, self.image):
            raise OSError("Impossible de préparer la photo")
        self.draft = None
        self.use_full_field()

    def use_full_field(self):
        self.draft = None
        self.region = None
        self.region_image = None

    def use_localized_region(self, left, top, side):
        self.draft = None
        height, width = self.visible.shape
        if not 0 < side <= 6 * max(height, width):
            raise ValueError("Dimensions du recadrage IMA++ hors limites.")
        self.region_image = copy_native_square(self.image, left, top, side)
        if not self.region_image[..., 3].any():
            raise ValueError("Le recadrage IMA++ ne recouvre pas l’embout.")
        self.region = left, top, side

    def write_region_input(self, destination):
        image = self.region_image if self.region is not None else self.image
        if not cv2.imwrite(destination, image):
            raise OSError("Impossible de préparer le recadrage pour SAM.")

    def automatic_point(self):
        height, width = self.visible.shape
        _, contour, _, _ = segment_mole_smart(self.crop)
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

    def _opencv_contour(self, mode, core=.75, probe=.85, wide=.9, growth=1.30):
        if self.region is None:
            image, field = self.crop, self.field > 0
        else:
            image = cv2.cvtColor(self.region_image, cv2.COLOR_BGRA2BGR)
            field = self.region_image[..., 3] > 0
        if mode == "OPENCV":
            mask, contour, method, _ = segment_mole_smart(image, core, probe, wide, growth, visible=field)
        else:
            if mode == "FIXED":
                raw, _ = segment_mole_fixed_threshold(image, core)
                method = "FIXE"
            elif mode == "HYSTERESIS":
                raw, _ = segment_mole_hysteresis(image, core, wide)
                method = "HYST"
            else:
                raise ValueError("Méthode de détourage inconnue.")
            mask, contour = _apply_robust_smoothing(raw, visible=field)
        if self.region is not None and mask is not None and contour is not None:
            left, top, _ = self.region
            mask, contour = self._project_contour(mask, contour, left, top)
        return mask, contour, method

    def preview_opencv(self, mode, core, probe, wide, growth, destination):
        return self._preview(*self._opencv_contour(mode, core, probe, wide, growth), destination)

    def preview_sam(self, logits_path, fx, fy, threshold, destination):
        logits = np.fromfile(logits_path, dtype="<f4")
        if logits.size != MASK_SIZE * MASK_SIZE:
            raise ValueError("Le résultat SAM est incomplet.")
        visible = self.region_image[..., 3] > 0 if self.region is not None else self.visible
        height, width = visible.shape
        scores = cv2.resize(logits.reshape(MASK_SIZE, MASK_SIZE), (width, height), interpolation=cv2.INTER_LINEAR)
        active = (scores > threshold) & visible
        x = min(int(fx * active.shape[1]), active.shape[1] - 1)
        y = min(int(fy * active.shape[0]), active.shape[0] - 1)
        _, labels = cv2.connectedComponents(active.astype(np.uint8))
        target = labels[y, x]
        if target == 0:
            raise ValueError("Place le point à l’intérieur du grain, puis réessaie.")
        component = labels == target
        if component.sum() >= .95 * visible.sum():
            raise ValueError("SAM a sélectionné presque toute la photo. Déplace le point sur le grain.")
        mask = component.astype(np.uint8) * 255
        smoothed, contour = _apply_robust_smoothing(mask, visible=visible)
        if contour is None or cv2.contourArea(contour) <= 0:
            # Le lissage peut effacer un très petit masque.
            contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
            contour = max(contours, key=cv2.contourArea)
            smoothed = mask
        left, top = self.region[:2] if self.region is not None else (0, 0)
        full_mask, full_contour = self._project_contour(smoothed, contour, left, top)
        return self._preview(full_mask, full_contour, "SAM", destination)

    def _project_contour(self, mask, contour, left, top):
        # Pas de mise à l'échelle : une translation entière vers le cadre natif.
        left += self.window[1].start
        top += self.window[0].start
        full = np.zeros(self.crop.shape[:2], np.uint8)
        slices = native_slices(full.shape, left, top, mask.shape[0])
        if slices is None:
            raise ValueError("Le contour est hors de l’image.")
        target, source = slices
        full[target] = mask[source]
        return full, contour + np.array([left, top], dtype=contour.dtype)

    def _preview(self, mask, contour, method, destination):
        self.draft = None
        if mask is None or contour is None or cv2.contourArea(contour) <= 0:
            raise ValueError("Aucun contour utilisable. Essaie SAM et place le point sur le grain.")
        area, diameter, image = measure_preview(self.crop, self.radius, contour, self.field)
        if not cv2.imwrite(destination, image):
            raise OSError("Impossible d’afficher l’aperçu.")
        self.draft = mask, contour, method
        return json.dumps({"area": area, "diameter": diameter})

    def save(self, output_dir):
        if self.draft is None:
            raise ValueError("Calcule un détourage avant de l’enregistrer.")
        result = json.loads(save_analysis(self.crop, self.radius, *self.draft, output_dir, visible=self.field))
        if self.region is not None:
            left, top, side = self.region
            result["native_region"] = [
                self.frame_origin[0] + self.window[1].start + left,
                self.frame_origin[1] + self.window[0].start + top,
                side,
            ]
        result["spacer_radius_px"] = int(self.radius)
        return json.dumps(result)

    def process_automatic(self, output_dir):
        self.draft = self._opencv_contour("OPENCV")
        mask, contour, _ = self.draft
        if mask is None or contour is None or cv2.contourArea(contour) <= 0:
            raise ValueError("Échec du détourage OpenCV dans la zone analysée.")
        return self.save(output_dir)
