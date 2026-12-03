# Labo de segmentation du grain

Les modèles utilisés sont SAM 2.1 Hiera Tiny et le U-Net adapté.
Le rapport courant et les poids locaux du U-Net se trouvent dans
`results/unet-adapte-v2/`. Le checkpoint `initial.pth` sert de base
pour les adaptations suivantes.

L'expérience utilise les crops du dermatoscope dans `tests/images`. Chaque
crop est apparié à sa vue OpenCV d'après les pixels communs. SAM reçoit le
centre du crop sur chaque photo et, sur quatre exemples, un second essai
avec un point choisi visuellement dans le grain.

## Reproduire sur Windows

Depuis ce dossier, avec Python 3.12 et PowerShell.

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install torch==2.8.0 torchvision==0.23.0 --index-url https://download.pytorch.org/whl/cpu
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe compare.py
```

Le premier lancement récupère les poids publics de
[SAM 2.1 Tiny](https://huggingface.co/facebook/sam2.1-hiera-tiny). Les photos
sont lues et traitées localement. Réutilisez le cache avec `--offline`, ou
indiquez le dossier des poids avec `--model-dir chemin --offline`. Pour
relancer le cas avec les poils, ajoutez `--only dee4d045 --output results/poils`.

## Lire les résultats

- `results/comparaison.jpg` montre le crop, le dessin OpenCV et le contour
  SAM en cyan. Le point fourni à SAM est en jaune.
  `results/comparaison_zoom.jpg` agrandit la zone autour du grain.
- `results/masks/` contient les masques SAM à la résolution de chaque crop.
- `results/mesures.csv` indique la surface du masque SAM en pixels, la part
  du champ visible couverte et le temps par essai. Le score SAM est une
  estimation interne utilisée pour choisir l'un des trois masques proposés.
  Une mesure de précision demanderait des contours de référence annotés.

Les résultats, les poids et l'environnement Python sont ignorés par Git.

## Premier essai

Sur CPU, les 17 points centraux et les 4 points manuels ont produit 21
masques en environ 2,9 secondes par essai (médiane, hors chargement du
modèle). Sur `dee4d045`, les deux points donnent un masque local autour
du grain malgré les poils, là où le contour OpenCV déborde largement.
Sur `c5df19d5`, SAM englobe une zone plus large que le contour OpenCV.

Avec le point central, quatre masques couvrent plus de 99 % du champ
visible (`15f9d8c9`, `7b97fb79`, `c426ab4a` et `f9d5ac33`), malgré des
scores SAM supérieurs à 0,98. Le point central seul n'est donc pas
suffisamment fiable pour automatiser le détourage sur ces captures.

## Deuxième essai avec un point proposé par OpenCV

L'option `--opencv-point` réutilise le seuillage existant de l'application.
Elle essaie le seuil strict de 0,75 puis celui de 0,85 si aucun contour
n'est trouvé. Dans la composante principale, elle choisit le pixel le
plus éloigné du bord. SAM reçoit ce point sur le crop original.

```powershell
.\.venv\Scripts\python.exe compare.py --offline --opencv-point --only 15f9d8c9 --only 7b97fb79 --only c426ab4a --only f9d5ac33 --output results/point-opencv
```

Le point calculé tombe visuellement dans le grain sur les quatre crops.
Sur chacun, le masque de SAM entoure le grain et couvre environ 1 à 1,6 %
du champ visible, contre plus de 99 % avec le point central. Le cas
`15f9d8c9` montre aussi une différence nette avec le contour OpenCV
enregistré, qui débordait largement. Cette comparaison visuelle porte
sur les quatre échecs du premier essai.

## Revue sur une sauvegarde

Une fois les poids ONNX préparés avec `app/download-sam-model.ps1`, lancez
la commande suivante depuis ce dossier. Le rapport compare les mêmes crops
avec OpenCV, la variante expérimentale et SAM 2.1. Le point automatique
utilisé par SAM est repéré en jaune.

```powershell
.\.venv\Scripts\python.exe evaluate_opencv.py ../../tests/grainbeaute_backup_20261203_1447.zip results/backup-20261203 --reference 3c2d6ca
```

Ouvrez `revue-detourages.html` dans le navigateur. Les avis peuvent être
exportés ou repris à partir d'un JSON. La variante reste dans le dossier
d'expérience en attendant cette revue.

## Dessiner les masques de référence

```powershell
.\.venv\Scripts\python.exe prepare_annotations.py ../../tests/grainbeaute_backup_20261203_1447.zip results/annotations/annoter.html
```

Ouvrez `annoter.html` dans le navigateur. Les boutons OpenCV et SAM 2.1
chargent un masque de départ. Le tracé se ferme au relâchement et remplace
le masque courant. Ajouter et Gommer retouchent ce masque au pinceau.
Validez chaque masque terminé et exportez les masques validés en JSON.
L’export contient des PNG à la résolution de chaque recadrage avec le
masque dans le canal alpha et l’identifiant du grain pour séparer les
grains d’entraînement et de test.

## Préentraîner et adapter le petit U-Net

Utilisez le fichier `isic2016_128.npz` de
[MedSegBench](https://zenodo.org/records/13358372), avec son MD5
`4fcee7c35a990f25f2c82ad3ed2f4f54`. L’expérience utilise PyTorch CPU
et ONNX Runtime. Depuis ce dossier, avec l’export JSON de l’éditeur
correspondant à la revue.

```powershell
.\.venv\Scripts\python.exe train_unet.py .cache/isic2016_128.npz results/annotations/annoter.html masques-grains-valides.json results/unet-adapte --holdout 2 5 7
```

Le modèle utilise les images d’entraînement publiques pour le préentraînement
et leur partition de validation pour choisir les poids. L’adaptation utilise
les annotations locales des grains d’entraînement. Les grains de test sont
réservés aux comparaisons du rapport final. Les deux exports ONNX prennent
une image RGB de 192 × 192 sans point et produisent des logits par pixel.
`mesures.csv` indique le Dice par photo et le temps de préparation,
d’inférence et de remise à la taille du recadrage sur le PC.

## Revoir uniquement le U-Net courant

```powershell
.\.venv\Scripts\python.exe review_unet_only.py <sauvegarde.zip> results/unet-adapte-v2/revue-unet.html
```

La revue utilise par défaut le modèle embarqué dans SAM Lab.
