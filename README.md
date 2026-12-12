# Livechat Android

Version mobile (Android) du **Livechat** : l'app se lie à ton Livechat comme sur PC, lit le salon
`#livechat-dump`, et affiche les médias qu'on t'envoie **par-dessus toutes tes autres apps**, avec
le même rendu que l'overlay Windows (pseudo + anneau vert, légende « meme » contourée, barre de
temps verte, mode plein écran / audio).

Réalisé avec **Grok et Claude**, pour **la couscouscorp**.

---

## Pourquoi Android est plus simple qu'iOS

Contrairement à iOS (qui imposait une fenêtre PiP), Android autorise un **vrai overlay** par-dessus
les autres applications et un **service de premier plan** qui reste connecté en arrière-plan. Donc :

- affichage **réellement par-dessus tout**, avec **click-through** (tes touches passent au travers),
  exactement comme l'overlay PC ;
- **réception en arrière-plan** sans garder l'app à l'écran ;
- **pas de limite de 7 jours**, pas de SideStore, pas de compte développeur : un simple **APK** à installer.

### À savoir (contraintes Android, pas des bugs)

- Il faut accorder **« Afficher par-dessus les autres applications »** (demandé au premier lancement).
- Mieux vaut **désactiver l'optimisation batterie** pour l'app (proposé automatiquement) afin que
  l'écoute ne soit pas coupée par le système.
- La réception se fait par **polling REST** toutes les ~3 s (comme la version iOS).

---

## Comment ça marche (résumé)

- **Récepteur, pas émetteur.** On continue d'envoyer les médias avec `/send` depuis Discord.
- **Liage identique au PC.** Dans Discord : `/link` → choisis tes serveurs → copie le lien.
  Colle-le dans l'app (ou ouvre-le, il déclenche `livechat://`). Le lien est **chiffré
  (AES-256-GCM, HKDF)** exactement comme pour le Launcher Windows et l'app iOS : l'app déchiffre
  le token du bot, ton User ID et tes serveurs, et range le token **chiffré via l'Android Keystore**
  (jamais en clair sur le disque).
- **Lecture du dump.** L'app interroge `#livechat-dump` par l'API REST Discord (pas besoin d'être
  « hôte »), filtre comme le PC : préfixe `[LIVECHAT]`, au moins une pièce jointe, message de moins
  de 5 min, cible `everyone` ou ton ID, jamais deux fois le même.
- **Affichage par-dessus tout.** Un service de premier plan ajoute une fenêtre overlay
  (`TYPE_APPLICATION_OVERLAY`) en click-through ; chaque média est dessiné au pixel près comme
  l'overlay Windows (image/GIF/vidéo/audio, pseudo + anneau vert, légende contourée, barre verte,
  animations rebond/fondu, durée 10 s par défaut).

---

## Compiler l'APK (sans rien installer)

La compilation se fait **sur GitHub**, gratuitement, sur une machine Linux.

1. Mets ce dossier dans un dépôt GitHub (par ex. `Pandoch/livechat-android`), branche `main`.
2. Le workflow `.github/workflows/build.yml` se lance tout seul : il compile et publie
   `Livechat.apk` dans la release **`latest`**.
3. Lien de téléchargement stable :
   `https://github.com/Pandoch/livechat-android/releases/latest/download/Livechat.apk`

## Installer sur le téléphone

1. Ouvre le lien ci-dessus depuis le téléphone et télécharge `Livechat.apk`.
2. Autorise « Installer des applications inconnues » pour ton navigateur quand Android le demande.
3. Ouvre l'APK pour l'installer, lance l'app, lie ton Livechat (`/link`), accorde l'affichage
   par-dessus les autres apps.

L'APK est signé avec une **clé stable** (commitée dans le dépôt) : les mises à jour s'installent
par-dessus la précédente, sans désinstaller. L'app ne contient **aucun secret** (le token vient du
`/link` de chaque utilisateur à l'exécution).

---

## Structure

```
app/src/main/
  AndroidManifest.xml          Permissions overlay + service de premier plan
  java/com/couscouscorp/livechat/
    LivechatApp.kt             Application + canal de notification
    linking/   LinkPayload (AES-GCM + HKDF), SecretStore (Keystore + validation token), Account
    discord/   DiscordRest, LivechatMessage (protocole), MediaPoller (lecture dump + routage)
    overlay/   OverlayTheme, MediaAsset (téléchargement/préparation), OverlayView (rendu fidèle),
               OverlayController (file d'attente + minutage + audio)
    service/   OverlayService (fenêtre overlay par-dessus tout + ExoPlayer vidéo + notif)
    ui/        MainActivity (liage + aperçu + diagnostic)
  res/                         Thème sombre, logo, icônes
.github/workflows/build.yml    CI Linux : compile et publie l'APK
```

Le format des messages `[LIVECHAT]` et le lien `/link` sont **compatibles** avec les versions PC et
iOS : un même serveur peut avoir des utilisateurs PC, iOS et Android en même temps.
