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
