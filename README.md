# Grain de Beauté — Suivi de grains de beauté (local)

Ce projet est né de la volonté de proposer un outil de suivi dermatologique qui garantit la vie privée de l'utilisateur. Pour cette raison, l'application est entièrement locale : aucune donnée ne quitte le téléphone.

L'objectif est de permettre de prendre des photos de grains de beauté et de suivre leur évolution dans le temps, en utilisant une application Android et un petit accessoire à imprimer en 3D.

## Fonctionnement

L'application s'appuie sur deux éléments :
1.  **Un embout en plastique (impression 3D) :** Il se place sur le téléphone pour maintenir une distance fixe entre l'appareil photo et la peau. Cela permet d'avoir une échelle de mesure constante.
2.  **Une analyse locale :** L'application calcule la surface (mm²) et la taille (mm) du grain de beauté à partir de la photo.

## Caractéristiques

*   **Données locales :** Les photos et les analyses restent sur le téléphone. Il n'y a pas de serveur et aucune donnée n'est envoyée sur internet.
*   **Aide à la mesure :** L'application utilise Python et OpenCV pour détourer le grain de beauté et extraire ses dimensions.
*   **Historique :** Les mesures sont enregistrées pour pouvoir observer les changements sur un graphique.

## Utilisation

1.  Imprimer l'accessoire 3D (fichiers dans le dossier `hardware/`).
2.  Prendre une photo en posant l'accessoire sur la peau.
3.  L'application enregistre la photo et affiche les mesures de taille et de surface.
4.  Dans une analyse, ouvrez **Corriger le détourage**, puis choisissez **OpenCV** ou **SAM 2.1**.
    Avec SAM, touchez le grain pour déplacer le point jaune. L'aperçu et les mesures
    deviennent le résultat de la capture après **Utiliser ce détourage**.

## Développement

Pour inclure SAM dans un build local, téléchargez les deux poids ONNX vérifiés
avant de lancer Gradle ou Android Studio. Les poids sont embarqués dans l'APK
et l'analyse se fait sur le téléphone, hors ligne.

Pour signer une version locale, les propriétés `MYAPP_RELEASE_*` peuvent
être placées dans le fichier ignoré `signing.properties` à la racine.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File app/download-sam-model.ps1
```

Le code a été écrit avec l'aide d'outils d'intelligence artificielle (Claude Code, Gemini), ce qui a permis de construire l'application rapidement en se concentrant sur les résultats et la logique métier. 

---

*Note : Cet outil ne donne pas de diagnostic médical. Il sert uniquement à prendre des mesures pour faciliter le suivi avec un dermatologue.*
