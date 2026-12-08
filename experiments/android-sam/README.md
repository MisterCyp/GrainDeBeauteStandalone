# Labo Grain — SAM

Application Android de test installable à côté de Grain de Beauté, avec son
propre historique. Le modèle est SAM 2.1 Hiera Tiny en ONNX flottant
([export et licence](https://huggingface.co/cstr/sam2.1-hiera-tiny-ONNX)).

1. Prenez une photo au dermatoscope avec la caméra arrière. La lampe est
   activée quand le téléphone le permet. Touchez l’aperçu pour faire le point.
2. Validez le JPEG. Le labo recherche l’embout et propose un point avec OpenCV.
3. Touchez ou glissez le point jaune sur le crop. SAM recalcule le masque
   au relâchement. Les boutons « Point OpenCV » et « Point central » permettent
   de comparer les deux choix sur la même photo.
   Cochez « OpenCV (vert) » et « SAM (cyan) » pour comparer les deux
   détourages ou n'afficher qu'un résultat.
4. Revenez dans l’historique pour reprendre un essai. La dernière segmentation
   enregistrée est restaurée à l’ouverture.

Le JPEG original, le crop, le contour OpenCV, chaque masque PNG et les coordonnées de chaque
essai sont enregistrés dans le stockage privé du labo sur le téléphone. Le
bouton « Exporter le ZIP » permet de les récupérer pour les prochains tests.
L’archive reste disponible après une désinstallation si elle est exportée
vers un emplacement indépendant de l’appli.

## Essayer le repérage U-Net sur une photo

Pour installer les poids courants dans `sam-lab`, depuis la racine du dépôt.

```powershell
Copy-Item experiments/deep-learning/results/unet-adapte-v2/unet-adapte-v2.onnx experiments/android-sam/src/main/assets/unet-adapte.onnx
```

Après validation d’une photo prise au dermatoscope, choisissez
**Repérer avec U-Net**. Le labo affiche un point et le contour orange
sur le recadrage. La case **U-Net (orange)** contrôle sa visibilité.
Les chronos indiquent les durées du repérage et de l’inférence ONNX.
La moyenne porte sur les essais de la photo ouverte. Le premier chargement du modèle est
chronométré à part. **Calculer SAM** utilise ensuite le point affiché.

## Essayer la localisation IMA++

Ouvrez une acquisition existante puis choisissez **Localisation IMA++**. Cet essai utilise le
crop circulaire natif sans annotation et reste entièrement séparé des mesures de surface et de
diamètre. L'écran montre le contour sélectionné en bleu, le cadre en jaune et le carré natif avec
son éventuel remplissage noir. Le seuil (0,025) et le coefficient de recadrage (2) peuvent être
modifiés puis restaurés.

Le modèle FP32 est partagé dans `shared/ima-localisation/assets/ima-plusplus-localisation-192.onnx`. Pour le régénérer depuis
le checkpoint epoch 29 et recréer les fixtures de parité :

```powershell
python experiments/IMAplusplus_audit004_scripts/export_localisation_onnx.py
```

Le test instrumenté `ImaPlusPlusLocalizationParityTest` compare le prétraitement, les
probabilités, la composante `center_weighted` et les coordonnées natives avec la référence PC.

## Construire

Depuis la racine du dépôt sous PowerShell, avec Android SDK et Java configurés.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File experiments/android-sam/download-model.ps1
.\gradlew.bat :sam-lab:assembleDebug
```

Le script vérifie les empreintes des modèles publics avant de les intégrer.
L’APK est produit dans `experiments/android-sam/build/outputs/apk/debug/`.
Les captures et la segmentation sont ensuite traitées hors ligne. Le temps
affiché comprend l’encodage au premier essai sur une image. Les essais suivants
sur cette image réutilisent son encodage en mémoire.
