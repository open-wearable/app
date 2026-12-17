# DCES — acquisition et audit temporel sous Windows

Objectif : mesurer l'acquisition simultanée sans prétendre synchroniser les horloges matérielles.

## Configuration avant la mesure

- OE gauche/droite : Pulse Oximeter en BLE, 50 Hz configurés.
- One Ring : PPG BLE, 50 Hz *nominaux/fixes*. Le SDK reconstruit actuellement les timestamps à partir des arrivées et de son ordonnanceur de paquets ; le débit observé peut être différent.
- Galaxy Watch5 Pro : aucun interrupteur de groupe visible. Dans Configure, choisir les cibles BLE 'Live stream' des capteurs PPG et HR/IBI et Apply Profiles ; l'acquisition continue démarre automatiquement au premier flux et s'arrête au dernier désactivé. Les fréquences natives Samsung PPG (25 Hz), HR/IBI (1 Hz) et ACC (25 Hz) sont fixes et seulement nominales. Pour la température et les capteurs Android, aucun taux garanti n'est affiché. La montre n'expose pas 'Record to SD card', qu'elle ne prend pas en charge : le Recorder Windows reste le moyen de sauvegarde.
- Faros 360 : connecter explicitement Faros 360 (COM7) sur Devices avant Start Recording. ECG mode 7 nominal 250 Hz, index d'échantillon et compteur de trames conservés. Le Faros ne fournit actuellement aucun ACC décodé dans OpenWearables ; ses offsets ACC mode 7 n'ont pas été qualifiés.

## Enregistrement

Dans Sensors > Recorder > Start Recording, mesurer pendant 120 s et Stop Recording sans éteindre les capteurs. Le Recorder n'ouvre un CSV que pour les sorties BLE dont le statut appliqué n'est pas Off. En l'absence de rapport d'état, le capteur reste enregistré par prudence. Un capteur activé mais silencieux peut encore produire un CSV vide (en-tête seulement).

Le fichier recording_metadata.json liste les flux sélectionnés et faros_connected_at_start. Chaque CSV contient le timestamp original, recorder_received_unix_us (lecture de l'horloge murale lors du callback sur PC) et recorder_observed_monotonic_us (horloge monotone commune au processus, sans origine Unix). Il ne s'agit pas de l'instant d'échantillonnage physique.

Pour Faros, les colonnes natives host_received_unix_us, host_received_monotonic_us, packet_counter, sample_index_in_packet, continuity_segment et les compteurs d'erreurs CRC et pertes sont préservées. Son timestamp ECG est relatif, reconstruit à 250 Hz.

## Vérification automatique du batch

Dans PowerShell à la racine C:\\Users\\Nicolas\\open-wearable, utiliser le chemin réel du dossier :

    python .\\app\\tools\\dces_sync_audit.py "C:\\Users\\Nicolas\\Documents\\Recordings\\OpenWearables_Recording_<date>" --require-faros

Le script lit uniquement les CSV et calcule les débits enregistrés, les timestamps non monotones, les répétitions de valeurs et le chevauchement des fenêtres observées sur PC. Il signale explicitement l'absence de Faros (code retour non nul avec --require-faros). Il ne corrige jamais arbitrairement un timestamp.

## Test de synchronisation physique (distinct du test cardiaque)

1. Activer les accéléromètres OE L/R, Ring et Watch, fixer ces quatre appareils au même support rigide.
2. Enregistrer 3 à 5 minutes et produire trois impulsions mécaniques isolées au début, au milieu et à la fin.
3. Détecter les pics d'accélération par appareil. Estimer les écarts et leur variation, en tenant compte des horloges natives, de la réception BLE et du jitter.
4. Si le Faros est connecté, enregistrer son ECG simultanément mais **ne pas** le comparer comme signal mécanique : son ACC n'est pas décodé. La comparaison ECG/PPG ultérieure inclura le temps de propagation physiologique de l'onde de pouls.

Pour calculer les offsets d'arrivée des trois impulsions sur le PC :
    
    python .\\app\\tools\\dces_sync_pulses.py "C:\\Users\\Nicolas\\Documents\\Recordings\\OpenWearables_Recording_<date>"

Ce test exige les quatre CSV d'accéléromètre avec recorder_observed_monotonic_us. Il détecte des pics de variation de vitesse vectorielle, les associe à +/-3 secondes de la référence OE gauche et affiche offset et variation en ms/min. Les différences incluent les paquets BLE et la latence des callbacks et ne sont donc pas une mesure directe de dérive des oscillateurs matériels. Si moins de trois événements correspondants sont détectés, le script échoue explicitement.

Le simple fait que deux horloges semblent proches, ou que les flux arrivent pendant les mêmes secondes, ne prouve pas une synchronisation physique. Les offsets et dérives nécessitent une calibration matérielle.

## Statut de la montre

Le batch PPG du 17 décembre 2026 contient environ 97 % de valeurs PPG consécutives identiques sur les trois canaux. Ce problème n'est pas résolu par les métadonnées ni par le contrôle physique des trackers. La version debug affiche les valeurs avant filtrage, les codes de statut, les compteurs RX, rejet et émission BLE. Ces diagnostics doivent être examinés sur le matériel avant toute validation physiologique.

Aucune modification de la configuration série ou de l'horloge du Faros n'est introduite par ce patch.
