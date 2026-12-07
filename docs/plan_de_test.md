# Plan de tests

Plan détaillé (critères « OK » de chaque test) : document « Plan de tests ESP32 : FOTA, BLE et Wi-Fi ».

Pour chaque couple carte / téléphone, lancer dans l'ordre et exporter le journal :

1. Connexions / déconnexions ×50
2. Aller-retour de commandes ×200
3. Mise à jour Bluetooth ×20
4. Mise à jour Wi-Fi ×20
5. Mise à jour coupée ×10
6. Fichiers invalides ×1
7. Transfert Wi-Fi ×10
8. Firmware piégé ×1
9. Flux de données ×60 (1 h), puis une nuit pour l'endurance

À vérifier à la main :
- **Autres appareils Bluetooth** (écouteurs, montre) pendant les tests 1 et 3 : aucune gêne.
- **Batterie du téléphone** après 1 h app fermée : 0 % pour l'app.
- **Courant de l'ESP32** (testeur USB) : en annonce, connecté, en mise à jour, Wi-Fi ouvert.
- **Désinstallation** : plus de fichier, aucun réseau Wi-Fi `BancTest-…` enregistré, aucun appareil
  appairé, aucune notification.
