"""Variante à noter sur les photos avant intégration à l’application."""

import cv2
import numpy as np

from mole_logic import _apply_robust_smoothing


def _skin_lightness(spacer_crop):
    # 1. Conversion en espace Lab pour une meilleure séparation des couleurs
    lab = cv2.cvtColor(spacer_crop, cv2.COLOR_BGR2LAB)
    l_channel = lab[:,:,0] # Luminosité

    # 2. Amélioration locale du contraste (CLAHE)
    clahe = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8,8))
    l_enhanced = clahe.apply(l_channel)

    # 3. Création d'un masque pour ignorer le noir (le plastique de l'embout)
    gray = cv2.cvtColor(spacer_crop, cv2.COLOR_BGR2GRAY)
    _, skin_mask = cv2.threshold(gray, 5, 255, cv2.THRESH_BINARY)

    skin_pixels = l_enhanced[skin_mask > 0]
    return l_enhanced, skin_mask, np.median(skin_pixels) if skin_pixels.size else None


def segment_mole_fixed_threshold(spacer_crop, thresh_ratio=0.75):
    """Isole le grain par rapport à la luminosité médiane de la peau."""
    return _fixed_threshold(*_skin_lightness(spacer_crop), thresh_ratio)


def _fixed_threshold(l_enhanced, skin_mask, median_l, thresh_ratio):
    if median_l is None:
        return None, None

    mole_thresh = median_l * thresh_ratio
    _, mole_mask = cv2.threshold(l_enhanced, mole_thresh, 255, cv2.THRESH_BINARY_INV)

    # On restreint le masque à la zone de peau uniquement
    mole_mask = cv2.bitwise_and(mole_mask, mole_mask, mask=skin_mask)

    # 5. Nettoyage (suppression des petits bruits/poils isolés)
    kernel = np.ones((3,3), np.uint8)
    mole_mask = cv2.morphologyEx(mole_mask, cv2.MORPH_OPEN, kernel)

    # 6. Extraction du contour principal
    contours, _ = cv2.findContours(mole_mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if contours:
        largest_contour = max(contours, key=cv2.contourArea)
        return mole_mask, largest_contour

    return None, None

def segment_mole_hysteresis(spacer_crop, core_ratio=0.75, wide_ratio=0.9):
    """
    Segmentation par hystérésis améliorée :
    1. Trouve le coeur du grain (seuil strict).
    2. Ne garde que le PLUS GRAND élément du coeur (isole le grain principal).
    3. Trouve la zone large (seuil permissif).
    4. Ne garde dans la zone large que ce qui touche le plus gros élément du coeur.
    """
    return _hysteresis(*_skin_lightness(spacer_crop), core_ratio, wide_ratio)


def _hysteresis(l_enhanced, skin_mask, median_l, core_ratio, wide_ratio, core_contour=None):
    if median_l is None:
        return None, None

    # 1. Masque "Coeur" (Strict)
    if core_contour is None:
        _, core_contour = _fixed_threshold(l_enhanced, skin_mask, median_l, core_ratio)
    if core_contour is None:
        return None, None

    # On crée un masque propre qui ne contient QUE le coeur principal
    clean_core_mask = np.zeros_like(skin_mask)
    cv2.drawContours(clean_core_mask, [core_contour], -1, 255, cv2.FILLED)

    # 3. Masque "Large" (Permissif)
    _, wide_mask = cv2.threshold(l_enhanced, median_l * wide_ratio, 255, cv2.THRESH_BINARY_INV)
    wide_mask = cv2.bitwise_and(wide_mask, wide_mask, mask=skin_mask)

    # 4. Propagation depuis le coeur principal
    core_radius = np.sqrt(cv2.contourArea(core_contour) / np.pi)
    bridge_radius = int(np.clip(round(core_radius * 0.15), 2, 7))
    diameter = bridge_radius * 2 + 1
    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (diameter, diameter))
    # Coupe les poils et stries qui relient le grain à d’autres zones sombres.
    opened = cv2.morphologyEx(wide_mask, cv2.MORPH_OPEN, kernel)
    distance = cv2.distanceTransform(cv2.bitwise_not(clean_core_mask), cv2.DIST_L2, 5)
    max_growth = float(np.clip(core_radius * 0.9, 8, 29))
    opened[distance > max_growth] = 0
    opened = cv2.bitwise_or(opened, clean_core_mask)
    _, labels = cv2.connectedComponents(opened, connectivity=8)
    overlaps = np.bincount(labels[clean_core_mask > 0])
    if overlaps.size <= 1:
        return clean_core_mask, core_contour
    main = int(np.argmax(overlaps[1:])) + 1
    final_mask = (labels == main).astype(np.uint8) * 255

    # 5. Extraction du contour final
    final_contours, _ = cv2.findContours(final_mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if final_contours:
        largest_final_cnt = max(final_contours, key=cv2.contourArea)
        return final_mask, largest_final_cnt

    return None, None

def segment_mole_smart(spacer_crop):
    """
    Choisit automatiquement la meilleure méthode de segmentation :
    - Calcule le ratio de croissance entre les seuils 0.75 et 0.85.
    - Si Ratio > 1.30 (bord flou) -> Utilise l'Hystérésis (0.75 -> 0.9).
    - Sinon (bord net) -> Utilise le Seuil Fixe 0.75.
    Applique ensuite un lissage robuste au résultat.
    """
    # 1. Calcul des aires pour décision
    prepared = _skin_lightness(spacer_crop)
    core, cnt_75 = _fixed_threshold(*prepared, 0.75)
    _, cnt_85 = _fixed_threshold(*prepared, 0.85)

    if cnt_75 is None: return None, None, "NONE", 0

    area_75 = cv2.contourArea(cnt_75)
    if area_75 == 0: return None, None, "NONE", 0

    area_85 = cv2.contourArea(cnt_85) if cnt_85 is not None else area_75
    growth_ratio = area_85 / area_75

    # 2. Décision automatique du masque brut
    method_name = ""
    if growth_ratio > 1.30:
        raw_mask, _ = _hysteresis(*prepared, 0.75, 0.9, core_contour=cnt_75)
        method_name = "HYST"
    else:
        raw_mask = core
        method_name = "FIXE"

    # 3. Application du lissage robuste final
    m, c = _apply_robust_smoothing(raw_mask)
    return m, c, method_name, growth_ratio
