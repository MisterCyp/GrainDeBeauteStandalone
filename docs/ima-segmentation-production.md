# Détourage de production IMA++

## Chaîne automatique

1. Détection OpenCV de l'embout existante.
2. Construction du crop circulaire natif, sans recadrage adaptatif intermédiaire.
3. Redimensionnement `INTER_AREA` en 192 × 192 et conversion RGB NCHW float32.
4. Une inférence ONNX FP32 avec `ima-plusplus-localisation-192.onnx`.
5. Sigmoïde, puis interpolation bilinéaire (`cv2.INTER_LINEAR`) des probabilités à la taille native.
6. Seuillage à 0,65 et sélection 8-connexe `center_weighted`.
7. Mesures et vecteur de caractéristiques calculés sur le masque natif.
8. Enregistrement de l'acquisition, du masque automatique et du masque final.

La session ONNX est partagée et sérialisée. La carte de probabilités native est conservée dans la
session de correction : déplacer le curseur ne relance pas le réseau.

## Correction

- **Indiquer le grain** ancre la composante. Si le seuil courant ne contient pas le point, la
  recherche descend par pas de 0,025 jusqu'à 0,025 et refuse une composante trop éloignée.
- **Contour plus large / plus serré** règle le seuil entre 0,025 et 0,99.
- **OpenCV** reste une méthode explicitement choisie par l'utilisateur.
- **Correction manuelle** propose navigation/zoom, ajout, retrait, taille du pinceau, annulation,
  rétablissement, masque vide et restauration de l'automatique. Les traits sont convertis en
  coordonnées natives et bornés au champ circulaire.

SAM et le second réseau EXP010 ne font pas partie de l'application de production. Les travaux du
Lab Grain restent dans le module expérimental et dans l'historique Git.

## Persistance

La migration Room 9 → 10 ajoute les chemins des masques automatique/final, les seuils automatique
et final, le drapeau de retouche manuelle et les versions du modèle/post-traitement. Les colonnes
sont nullables ou disposent d'une valeur par défaut, donc les acquisitions existantes ne sont ni
recalculées ni modifiées.

Versions enregistrées :

- modèle : `ima-plusplus-exp006-008-epoch29-200993-fp32` ;
- post-traitement : `exp013-v2-bilinear-center-weighted-v1`.

## Vérification

Les tests Python de `app/src/test/python/test_ima_segmentation.py` couvrent l'interpolation
bilinéaire, `center_weighted`, l'ancrage et la baisse de seuil, la prédiction vide et les pinceaux.
La compilation et les essais instrumentés Android sont volontairement laissés à Android Studio.
