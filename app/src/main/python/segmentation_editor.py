import json

import cv2
import numpy as np

from analysis_runner import _display_crop, load_capture_frame, measure_preview, save_analysis, tight_window
from ima_segmentation import (
    MODEL_VERSION, POSTPROCESS_VERSION, largest_contour, paint_stroke,
    resize_probabilities, select_component,
)
from mole_logic import _apply_robust_smoothing, segment_mole_fixed_threshold, segment_mole_hysteresis, segment_mole_smart


class SegmentationEditor:
    def __init__(self, original, preview_crop):
        self.crop, self.radius, self.field, self.frame_origin = load_capture_frame(original)
        self.window = tight_window(self.crop)
        self.image = _display_crop(self.crop, self.field)
        self.visible = self.image[..., 3] > 0
        if not cv2.imwrite(preview_crop, self.image):
            raise OSError("Impossible de préparer la photo")
        self.probabilities = None
        self.draft = None
        self.automatic_mask = None
        self.automatic_threshold = None
        self.final_threshold = None
        self.anchor = None
        self.manual_edits = False
        self.undo_stack = []
        self.redo_stack = []

    def load_ima_probabilities(self, path):
        values = np.fromfile(path, dtype="<f4")
        if values.size != 192 * 192:
            raise ValueError("La prédiction IMA++ est incomplète.")
        self.probabilities = resize_probabilities(values.reshape(192, 192), self.visible.shape)

    def _to_full_mask(self, display_mask):
        full = np.zeros(self.crop.shape[:2], np.uint8)
        full[self.window] = display_mask.astype(np.uint8) * 255
        full[self.field == 0] = 0
        return full

    def _display_mask(self, full_mask):
        return (full_mask[self.window] > 0) & self.visible

    def _set_draft(self, mask, method, threshold=None):
        contour = largest_contour(mask)
        if contour is None or cv2.contourArea(contour) <= 0:
            raise ValueError("Aucun contour utilisable. Indique le grain ou utilise la correction manuelle.")
        self.draft = mask.astype(np.uint8), contour, method
        self.final_threshold = threshold

    def _preview(self, destination):
        if self.draft is None:
            raise ValueError("Aucun masque à afficher.")
        mask, contour, _ = self.draft
        area, diameter, image = measure_preview(self.crop, self.radius, contour, self.field)
        if not cv2.imwrite(destination, image):
            raise OSError("Impossible d’afficher l’aperçu.")
        return json.dumps({"area": area, "diameter": diameter})

    def preview_ima(self, threshold, anchor_x, anchor_y, destination):
        if self.probabilities is None:
            raise ValueError("La prédiction IMA++ n’est pas chargée.")
        anchor = None
        if anchor_x >= 0 and anchor_y >= 0:
            anchor = (anchor_x * self.visible.shape[1], anchor_y * self.visible.shape[0])
            self.anchor = (float(anchor_x), float(anchor_y))
        selected, used_threshold = select_component(self.probabilities, threshold, self.visible, anchor)
        if selected is None:
            raise ValueError("IMA++ ne trouve aucune région pertinente près du point indiqué. Utilise le pinceau manuel.")
        full = self._to_full_mask(selected)
        self._set_draft(full, "IMA++", used_threshold)
        if self.automatic_mask is None:
            self.automatic_mask = full.copy()
            self.automatic_threshold = float(threshold)
        self.manual_edits = False
        self.undo_stack.clear()
        self.redo_stack.clear()
        result = json.loads(self._preview(destination))
        result["threshold_used"] = float(used_threshold)
        return json.dumps(result)

    def preview_opencv(self, mode, core, probe, wide, growth, destination):
        if mode == "OPENCV":
            mask, contour, method, _ = segment_mole_smart(
                self.crop, core, probe, wide, growth, visible=self.field > 0,
            )
        else:
            if mode == "FIXED":
                raw, _ = segment_mole_fixed_threshold(self.crop, core)
                method = "FIXE"
            elif mode == "HYSTERESIS":
                raw, _ = segment_mole_hysteresis(self.crop, core, wide)
                method = "HYST"
            else:
                raise ValueError("Méthode OpenCV inconnue.")
            mask, contour = _apply_robust_smoothing(raw, visible=self.field > 0)
        if mask is None or contour is None:
            raise ValueError("OpenCV ne trouve aucun contour utilisable.")
        self.draft = mask.astype(np.uint8), contour, method
        self.final_threshold = None
        self.manual_edits = False
        self.undo_stack.clear()
        self.redo_stack.clear()
        return self._preview(destination)

    def begin_manual(self, empty, destination):
        full = np.zeros(self.crop.shape[:2], np.uint8) if empty or self.draft is None else self.draft[0].copy()
        self.draft = (full, largest_contour(full), "MANUEL")
        self.manual_edits = True
        self.undo_stack.clear()
        self.redo_stack.clear()
        return self._preview_manual(destination)

    def apply_brush(self, points_json, radius_px, add, destination):
        if self.draft is None:
            self.begin_manual(True, destination)
        points = json.loads(points_json)
        if not points:
            return self._preview_manual(destination)
        current = self._display_mask(self.draft[0]).astype(np.uint8)
        self.undo_stack.append(current.copy())
        if len(self.undo_stack) > 30:
            self.undo_stack.pop(0)
        self.redo_stack.clear()
        radius = max(1, int(round(radius_px)))
        pixel_points = [
            (int(np.clip(p[0] * current.shape[1], 0, current.shape[1] - 1)),
             int(np.clip(p[1] * current.shape[0], 0, current.shape[0] - 1))) for p in points
        ]
        current = paint_stroke(current, pixel_points, radius, add, self.visible)
        return self._set_manual_display(current, destination)

    def undo_manual(self, destination):
        if not self.undo_stack:
            return self._preview_manual(destination)
        self.redo_stack.append(self._display_mask(self.draft[0]).astype(np.uint8))
        return self._set_manual_display(self.undo_stack.pop(), destination)

    def redo_manual(self, destination):
        if not self.redo_stack:
            return self._preview_manual(destination)
        self.undo_stack.append(self._display_mask(self.draft[0]).astype(np.uint8))
        return self._set_manual_display(self.redo_stack.pop(), destination)

    def restore_automatic(self, destination):
        if self.automatic_mask is None:
            raise ValueError("Aucun masque automatique initial n’est disponible.")
        self._set_draft(self.automatic_mask.copy(), "IMA++", self.automatic_threshold)
        self.manual_edits = False
        self.undo_stack.clear()
        self.redo_stack.clear()
        return self._preview(destination)

    def _set_manual_display(self, display_mask, destination):
        full = self._to_full_mask(display_mask > 0)
        self.draft = (full, largest_contour(full), "MANUEL")
        self.manual_edits = True
        return self._preview_manual(destination)

    def _preview_manual(self, destination):
        if self.draft is None or self.draft[1] is None:
            if not cv2.imwrite(destination, self.image):
                raise OSError("Impossible d’afficher le masque manuel vide.")
            return json.dumps({"area": 0.0, "diameter": 0.0})
        return self._preview(destination)

    def save(self, output_dir):
        if self.draft is None or self.draft[1] is None:
            raise ValueError("Le masque final est vide.")
        result = json.loads(save_analysis(
            self.crop, self.radius, *self.draft, output_dir, visible=self.field,
            automatic_mask=self.automatic_mask,
        ))
        result.update({
            "spacer_radius_px": int(self.radius),
            "automatic_threshold": self.automatic_threshold,
            "final_threshold": self.final_threshold,
            "manual_edits": self.manual_edits,
            "model_version": MODEL_VERSION,
            "postprocessing_version": POSTPROCESS_VERSION,
        })
        return json.dumps(result)
