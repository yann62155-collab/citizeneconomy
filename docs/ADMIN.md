# Documentation administrateur

## Monnaie
L'écu, plus petite unité 1. Pièces : bronze 1, argent 10, or 100, platine 1000. Au dépôt, le mod retire les pièces nécessaires (petites d'abord) et **rend la monnaie en plus grosses pièces**. Au retrait, il donne le montant en plus grosses pièces ; si l'inventaire est plein, le reste tombe au sol.

## Menu d'administration (`/ceconomy admin`)
Tableau de bord, puis :
1. **Entreprises** : liste, statut, caisse. 2. **Demandes** : informations sur le demandeur, accepter, refuser, demander des modifications (note de l'admin). 3. **Joueurs** : soldes. 4-6. **Propriétaires / Gérants / Employés** : transfert de propriété, retrait d'un gérant, licenciement. 7. **Taxes**. 8. **Trésorerie**. 9. **Historique bancaire**. 10. **Historique fiscal**. 11. **Annonces** (retrait, suspension de la publication d'une entreprise). 12-13. **Suspension / Fermeture** d'entreprise (motif obligatoire ; la fermeture est irréversible). 14. **Journal administratif**. 15. **Paramètres** (fuseau horaire, sauvegardes, vérification des soldes). 16. **Limites d'annonces**.

Chaque action sensible demande un motif et est écrite dans le **journal administratif**.

## Taxes
- Trois taxes : **entreprise** (base chiffre d'affaires ou bénéfice), **revenus personnels** (types de revenus choisis par l'admin), **salaires** (optionnelle).
- Taux en pourcentage (ex : `12,5`), stocké en points de base. Activation/désactivation, mode **Déclaration** (le contribuable paie depuis son écran Impôts) ou **Automatique**, exonérations par joueur ou entreprise.
- Fréquence par défaut : hebdomadaire, clôture le **dimanche 00:00** (fuseau réglable, Europe/Paris recommandé). Les modifications **s'appliquent à la période suivante, jamais rétroactivement**, et ne changent pas les déclarations déjà émises.
- Pas de double imposition : seuls les salaires et les paiements de factures comptent comme revenus imposables ; les virements entre comptes ne sont jamais taxés.
- L'argent des taxes arrive dans le **trésor royal** (« l'entreprise du royaume »).

## Trésor royal
Solde, entrées/sorties sur 30 jours par catégorie, historique. Dépenses royales : vers un joueur, vers une entreprise (`@NomEntreprise`) ou en pièces ; **motif obligatoire**, consigné au journal. Les revenus administratifs (amendes…) se versent en pièces.

## Paie et planificateur
Toutes les minutes : clôture fiscale, paie (une fois par période, identifiants déterministes → impossible de payer deux fois), factures en retard, sauvegarde si l'intervalle est écoulé. Au tout premier lancement la paie et les taxes s'alignent sur la période courante **sans rattrapage rétroactif**.

## Sauvegarde et restauration
Sauvegardes dans `<monde>/citizeneconomy/backups/` (copie cohérente SQLite). Pour restaurer : arrêter le serveur, remplacer `citizeneconomy.db` par une sauvegarde, redémarrer. Le mod refuse de démarrer sur une base plus récente que lui. Menu Paramètres → « Vérifier les soldes » compare chaque solde au grand livre.

## Limites connues
- Un crash du serveur **exactement** entre le débit d'un retrait et la remise des pièces peut faire perdre les pièces (le débit est fait en premier pour empêcher toute duplication). Les retraits annulés (joueur déconnecté) sont compensés.
- Les destinataires de virements doivent s'être connectés au moins une fois.

## Noms RP et numéros de hibou (plus de pseudo Minecraft)
Les joueurs ne se désignent et ne se voient **jamais par leur pseudo Minecraft** : tout (virements, factures, recrutements, caisse, rachats, clients de la banque, annonces, notifications, panneau web) fonctionne avec le **nom RP** (« Prénom Nom » de la fiche de recensement) ou, si **Hibou Postal** (`hiboupostal`) est installé, avec le **numéro de hibou** (`0007`, `7`, `#7` ou `n°7`).
- Pour désigner quelqu'un il faut donc que son **recensement soit fait** (sinon il apparaît comme « Citoyen sans fiche » et on ne peut pas le trouver par son nom).
- Si deux citoyens portent exactement le même nom RP, l'écran répond « Plusieurs citoyens portent ce nom » : utiliser le numéro de hibou.
- Les **administrateurs** gardent le pseudo pour la modération : ils peuvent s'en servir pour désigner un joueur, et leurs écrans (journal d'audit, liste des joueurs, demandes d'entreprise, fiche de recensement) affichent « Prénom Nom (pseudo) ».
- Techniquement, le pseudo reste enregistré dans la table `players` ; une vue `v_players` (migration V11) fournit le nom RP à toutes les requêtes d'affichage. Un personnage rangé (Citizen Personnage) suit sa fiche de recensement, donc son nom RP.
- Les factures vers une entreprise restent par nom d'entreprise ou `@matricule`.

## Annonces dans le chat
Chaque **annonce publique** publiée par une entreprise est affichée dans le chat de tous les joueurs connectés : `[Annonce] NomDeLEntreprise — Catégorie : Titre` (cliquable : ouvre le panneau des annonces). Les annonces **internes** ne vont qu'aux membres de l'entreprise, par notification. Pour couper l'affichage général : `serverconfig/citizeneconomy-server.toml`, `publicAnnouncementsInChat = false`. Les limites anti-spam (annonces par heure, délai) s'appliquent toujours.

## Matricule des entreprises

Chaque entreprise possède un matricule unique au format `E-0001`, affiché sur sa fiche, dans « Mes entreprises » et dans la liste admin des entreprises.
- Les entreprises déjà existantes reçoivent automatiquement leur matricule au premier démarrage avec cette version (migration V3, sauvegarde automatique avant migration).
- Partout où l'on désigne une entreprise (payer `@E-0003`, facturer une entreprise, exonération d'impôt), on peut saisir le **nom**, le **matricule** (`E-0003`) ou simplement le numéro (`3`).
- Le matricule ne change jamais, même si l'entreprise est suspendue ou fermée.

## Annonces à l'écran (HUD)

Chaque annonce **publique** s'affiche pendant 15 secondes à gauche de l'écran de tous les joueurs connectés : nom de l'entreprise en tête, puis le titre, puis le texte complet. Si plusieurs annonces arrivent, elles se suivent (5 en attente au maximum). Désactivable dans la config serveur : `publicAnnouncementsHud = false`. Les annonces internes ne sont jamais affichées. Le protocole réseau passe en version 2 : le serveur et tous les clients doivent avoir la même version du mod.

## Panneau web des entreprises (port 30039)

Le mod ouvre un site de gestion des entreprises, avec les mêmes écrans et les mêmes règles que le menu en jeu : tout ce qui est fait sur le site est exécuté directement par le serveur.

**Deux accès**
- **Patron** : en jeu, `/ceconomy web` donne un code à 8 chiffres (valable 5 minutes, à usage unique). Réservé aux joueurs qui détiennent une entreprise ; ils gèrent toutes les entreprises qu'ils possèdent.
- **Conseil royal** : mot de passe (par défaut `2007`). Accès patron à toutes les entreprises : employés, salaires, droits, finances de l'entreprise, annonces, factures, impôts.

**Disponible sur le site** : fiche entreprise, employés (recruter, licencier, salaire, grade, droits, gérant), finances (paiements depuis le compte de l'entreprise), annonces, factures, impôts de l'entreprise, Académie (élèves, maisons, points, parchemins), journal (entreprise JOU : écrire les articles — titre, rubrique, paragraphes, interviews, images envoyées depuis le PC ou le téléphone —, les proposer, relire, publier, remettre en brouillon ou supprimer ; un article commencé en jeu se continue sur le site et inversement ; il faut Citizen Journal 1.2.0 ou plus), clients et taux de la banque (entreprise BAN).
**Banque personnelle sur le site (joueurs connectés avec leur code)** : solde, historique, virements, Livret A (verser / retirer), apport et retrait entre son compte et la caisse de l'entreprise.
**Réservé au Conseil royal** : toute la partie administration du menu en jeu (demandes de création, entreprises, joueurs, impôts, transactions, annonces, journal d'audit, réglages, limites, trésorerie royale, sauvegardes). Les patrons n'y ont jamais accès.
**Non disponible sur le site, pour personne** : dépôt/retrait en pièces (il faut l'inventaire d'un joueur en jeu). Le Conseil royal n'a pas de banque personnelle (il passe par la Trésorerie royale).

**Configuration** (fichier de config serveur du mod, section `web`) : `enabled`, `port` (30039), `bindAddress`, `councilPassword`, `publicUrl` (adresse affichée par `/ceconomy web`).
**À faire :**
1. Changez `councilPassword` : la valeur par défaut est connue et le serveur affiche un avertissement tant qu'elle n'est pas modifiée. Un mot de passe vide désactive l'accès Conseil.
2. Ouvrez le port TCP 30039 chez l'hébergeur (BoxToPlay), comme pour les autres panneaux web.

**Sécurité** : sessions de 2 h, verrouillage 10 min après 5 échecs de connexion par adresse, aucune action n'est crue côté navigateur (le serveur revérifie droits et montants). Le site est en HTTP simple : le mot de passe circule en clair sauf si vous placez un reverse proxy HTTPS devant.

## Recensement des citoyens (`/recensement`)
- Réservé aux **employés de la couronne**, aux admins et au Conseil royal (voir « Personnel du royaume » plus bas). Les autres joueurs ne peuvent ni lancer `/recensement` ni remplir leur fiche : ils voient seulement leur fiche (bouton « Ma fiche de citoyen »).
- La profession est automatique : le secteur de l'entreprise active du citoyen (propriétaire, sinon gérant, sinon employé), « Sans emploi » sinon. Un agent peut fixer une profession à la main.
- Tant que sa fiche n'est pas validée, le joueur reçoit un rappel à chaque connexion l'invitant à se présenter à un employé de la couronne.
- L'agent peut enregistrer, valider, rouvrir ou effacer une fiche. Chaque action est inscrite au journal et notifiée au joueur.
- Les fiches sont affichées dans la liste Tab par le mod **Citizen Tab** (à la place du pseudo), via l'API `fr.citizen.economy.api.Recensement`.

## Personnel du royaume et recensement

**Employés de la couronne** : Administration → *Personnel du royaume* (ou panneau web du Conseil royal). Recruter un joueur (pseudo ou n° de hibou), lui donner un titre (ex. Greffier) et un salaire en écus par période de paie. Le salaire est versé par la **trésorerie royale** à chaque paie, une seule fois par période, comme les salaires d'entreprise. Si la trésorerie est vide, le salaire est impayé et l'employé est prévenu.

**Recensement** : seuls les employés de la couronne, les admins et le Conseil royal peuvent recenser. `/recensement` est refusée aux autres joueurs. L'agent ouvre la liste des citoyens, remplit la fiche (prénom, nom, âge, profession facultative), enregistre puis valide. Un joueur voit seulement sa propre fiche, sans pouvoir la modifier.

## Emblèmes des entreprises (restrictions de Citizen Métiers)

L'emblème d'une entreprise est son **métier**. Citizen Métiers s'en sert : les joueurs qui n'appartiennent pas à une entreprise du bon métier sont bloqués pour les fabrications réservées.

| Emblème | Fabrications réservées |
|---|---|
| `FOR` (forgeron) | armures, lettres beuglantes, cartons |
| `MEN` (menuisier) | lettres beuglantes, colis, portes à clé, clés |
| `RES` (restaurant) | toute la nourriture |
| `TAV` (taverne) | nourriture et boissons |
| `POT` (potionniste) | potions et totems |
| `POI` (poissonnier) | préparation du poisson |
| `JOU` (journal) | aucune restriction ; donne accès à la rédaction du journal (mod Citizen Journal) |
| `ACA` (académie) | aucune restriction ; ses employés sont les professeurs (`/professeur`) |
| `BAN` (banque) | aucune restriction |
| `AUC` (aucun) | aucune restriction |
| *(vide)* | Citizen Métiers devine d'après le secteur et le nom |

À la création d'une entreprise le joueur saisit l'un de ces codes à 3 lettres (les noms complets sont aussi acceptés et convertis) (ou le laisse vide). **Entreprises déjà créées** : Administration → Entreprises, écrire l'emblème dans le champ du bas puis cliquer sur « Emblème » à côté de l'entreprise (aussi possible depuis le panneau web du Conseil royal). Un patron ne peut pas changer l'emblème de sa propre entreprise. Pour qu'une entreprise n'ait aucune restriction pour ses employés, mettre `AUC` (ou `BAN`).

## Caisse, stock et comptabilité (portail web et en jeu)
Chaque entreprise a une **Caisse**, un **Stock**, une **Comptabilité** et un écran **Rachat de minerais**.
- Permissions (à donner aux employés) : *Tenir la caisse*, *Gérer le stock*, *Comptabilité*. Le patron et les gérants les ont toutes. Un employé qui n'a que « annonces » n'a pas accès au portail web.
- **Article** : prix de vente, coût, stock, seuil d'alerte, prix de rachat (facultatif) et **marge en %** (facultatif). Avec une marge, le prix de vente suit le coût moyen pondéré à chaque réapprovisionnement.
- **Vente** : sans client = vente au comptoir (encaissée tout de suite en comptabilité, les pièces ne sont pas déposées automatiquement) ; avec un client (pseudo ou @matricule) = facture ; le stock est réservé et rendu si la facture est refusée ou annulée.
- **Rachat de minerais** : le patron fixe le prix de rachat de chaque article. Un employé avec « Gérer le stock » choisit le vendeur et la quantité : l'entreprise paie le joueur par virement bancaire, le stock augmente au prix de rachat, une facture R-xxxxxx est enregistrée. Ce n'est ni une dépense ni une recette imposable (c'est du stock).
- **Comptabilité** : calculée depuis les vraies données (banque, ventes, stock, factures, impôts dus), avec journal en partie double et écritures manuelles (qui ne bougent jamais l'argent de la banque).

## Connexion Discord du portail et métiers dans Discord
1. Portail développeur Discord → votre application → OAuth2 : ajoutez la redirection `<publicUrl>/auth/discord/callback` et recopiez Client ID / Client Secret dans la section `discord` de la config de Citizen Economy (`clientId`, `clientSecret`, `redirectUri` si différent). Sans Client ID, le bouton n'apparaît pas.
2. Le joueur doit avoir fait `/pseudo` (Citizen Discord) : c'est la seule liaison utilisée. La connexion Discord ne donne jamais l'accès Conseil/admin et exige un droit de travail dans une entreprise.
3. Métiers → rôles Discord (Citizen Discord 1.4.0+) : désactivé par défaut (`roles_metiers_actif`). Créez les rôles à la main, placez le rôle du bot au-dessus d'eux ; le bot ne crée ni ne supprime de rôle. Seules les entreprises avec un emblème (FOR, MEN, RES, TAV, POT, POI) donnent un métier. Envoi toutes les `syncMinutes` minutes, ou tout de suite avec `/ceconomy discord`.

## Coffres d'entreprise
Un coffre ordinaire marqué au nom d'une entreprise : seuls ses membres (patron, gérants, employés) l'ouvrent. Rien à installer côté joueur (console comprise).
- **Donner un coffre (admin)** : `/ceconomy chest give <joueur> <entreprise>` (nom ou numéro). Le coffre est nommé « Coffre de <entreprise> » et brille.
- **Poser** : seuls le patron ou un gérant de cette entreprise peuvent le poser ; il est enregistré à cet instant. Un coffre posé contre lui (grand coffre) en devient une moitié, protégée aussi.
- **Ouvrir** : tous les membres actifs. Les autres reçoivent un message et le coffre reste fermé. Les admins peuvent toujours l'ouvrir.
- **Casser** : patron, gérants et admins seulement. Les explosions ne détruisent pas ces coffres. Un entonnoir ne peut pas être posé contre eux par un non-gérant.
- Un licenciement ou une embauche prend effet en moins de 5 secondes (cache rafraîchi régulièrement).
- **Limites** : un entonnoir posé par un membre, un piston ou un autre mod peut encore déplacer le contenu. Un coffre cassé laisse un coffre ordinaire (non lié) : redonnez-en un si besoin.

## Banque : comptes basique / Premium et Livret A

- **Compte basique** : gratuit et créé automatiquement pour tous. **Plafond 2 000 écus** : une entrée d'argent (dépôt, virement, salaire, paiement…) qui ferait dépasser 2 000 écus est **refusée** avec un message clair. Les soldes déjà supérieurs ne sont pas touchés, mais ne peuvent plus rien recevoir. Un salaire que le compte ne peut pas recevoir reste **impayé** (le salarié est notifié, la paie continue pour les autres).
- **Compte Premium** : aucune limite. Ouvert par le personnel de la banque ; le prix fixé par le patron est prélevé sur le compte du joueur et versé à la banque.
- **Livret A** : plafond **20 000 écus**. Le joueur verse / retire depuis l'écran *Banque* (boutons « Verser sur le Livret » / « Retirer du Livret »). Le retrait vers le compte est soumis au plafond du compte basique.
- **Rendement** : versé **chaque jour** (fuseau `tax.zone`) par le **Trésor royal** ; la banque garde le **prélèvement** (% du rendement). Si le Trésor est insuffisant, le rendement du jour est sauté (pas de dette). Rattrapage maximum : 7 jours après une panne.
- **La banque** = la première entreprise active avec l'emblème **BAN**. Sur sa fiche : « Clients de la banque » (permission **Ouvrir les comptes**, donnée d'office aux gérants) et, pour le patron, « Taux et tarifs » (taux d'épargne en % par jour, prélèvement en %, prix du Premium).
- **Plafond de sécurité du taux** : 1 % par jour par défaut ; un administrateur peut le changer (écran *Taux et tarifs*, bouton « Fixer le plafond »).
- Limites connues : un versement juste avant minuit rapporte le rendement complet du jour ; pas de fermeture de Livret ; le contrôle d'intégrité des livrets est `SavingsManager.verify()` (non affiché en jeu).


## Académie : pièces académiques

- Chaque **élève** d'une Académie active (emblème ACA) reçoit **1 pièce académique par heure de jeu** (minutes connectées cumulées, gardées entre deux connexions), directement dans son inventaire (au sol s'il est plein). Il voit sa progression dans *Ma banque*.
- L'élève apporte ses pièces à la banque. Le banquier les lui paie **20 écus** la pièce (virement ou pièces), puis clique sur **« Racheter les pièces académiques »** sur la fiche de la banque : toutes les pièces de son inventaire sont retirées et la banque reçoit **22 écus par pièce** (argent créé par le serveur), soit 2 écus de bénéfice par pièce.
- Le bouton est réservé aux membres de la banque qui ont le droit « Ouvrir les comptes » ou « Gérer les finances ». Il ne marche qu'en jeu (il faut l'inventaire du banquier).

## Agent immobilier : maisons à louer (emblème IMM)

1. **Admin** : `/cmaison baton` donne le bâton d'arpenteur. Clic gauche = coin 1, clic droit = coin 2, accroupi + clic droit sur la porte = porte. Puis `/cmaison creer <nom>`. La maison apparaît aussitôt dans le bouton **Maisons** de toutes les agences immobilières. `/cmaison liste`, `/cmaison supprimer <n°>`.
2. **Agent** : *Maisons → Louer* : nom RP du locataire et loyer par semaine. Le joueur accepte dans *Ma banque* (offre valable 3 jours) et paie tout de suite la 1re semaine (jusqu'au samedi 22 h suivant, au moins 24 h).
3. **Chaque samedi à 22 h** (heure du royaume), le loyer est prélevé sur le compte du locataire au profit de l'agence, même s'il n'est pas connecté. S'il n'a pas assez : il perd ses droits, la maison redevient libre.
4. **Droits** : seuls le locataire, les agents immobiliers (pour faire visiter) et les admins ouvrent la porte. Dans la zone, seul le locataire pose des blocs, même si WorldGuard l'interdit ; il ne casse que les blocs qu'il a posés, jamais la bâtisse de la maison. Quand il part, ce qu'il a posé reste et fait partie de la maison.

**Avec Hibou Postal** : partout où l'on désigne un joueur (prêts, locations, recrutement, virements, factures), on peut écrire son **nom RP ou son numéro de hibou**. Les avis importants des maisons (offre, loyer payé, impayé), des prêts (offre, échéance manquée, reprise) et des grades arrivent aussi en **lettre scellée par hibou** (en main, dans la boîte aux lettres, ou à la connexion), en plus du message dans le chat.

## Banque : prêts aux joueurs

Bouton **Prêts** sur la fiche de l'entreprise banque (emblème BAN), visible avec le droit « Ouvrir les comptes » ou « Gérer les finances ».

1. **Évaluer le risque** : nom RP du citoyen, montant et durée (1 à 90 jours). Le score va de 0 (sûr) à 100 (très risqué). Il tient compte de l'épargne (compte et Livret A), des revenus des 30 derniers jours face à l'échéance, de l'ancienneté sur le serveur, des factures en retard ou refusées, des prêts déjà remboursés, manqués ou repris, des prêts en cours et du compte Premium. Un taux est conseillé (5 % à 35 % selon le risque).
2. **Proposer le prêt** (patron ou gérant de la banque) : la banque choisit le taux d'emprunt, en % sur toute la durée. Le joueur reçoit l'offre, valable 3 jours, et l'accepte ou la refuse dans *Ma banque*. À l'acceptation, le montant passe du compte de la banque à celui du joueur.
3. **Chaque jour**, l'échéance (total à rendre ÷ nombre de jours) est prélevée sur le compte du joueur au profit de la banque. S'il n'a pas assez, ce qu'il a est prélevé, l'échéance est notée comme manquée et le reste est reporté. Le joueur peut rembourser tout de suite (« Rembourser maintenant »).
4. **Plus whitelist** (whitelist de Citizen Discord, sinon celle de Minecraft ; vérifiée toutes les 15 minutes et confirmée par deux vérifications à 10 minutes d'écart) : le reste dû est repris automatiquement sur le compte du joueur, puis sur son Livret A. Ce qui ne peut pas être repris est noté comme perte de la banque. Si aucune whitelist n'est active, rien n'est repris.

La banque ne prête pas à ses propres membres, et un joueur n'a qu'une offre en attente à la fois.

## Recettes de fabrication (stock)

- Écran **Stock → Recettes** (en jeu et sur le panneau web). Réservé au droit « Gérer le stock » ; la lecture suit les droits de lecture du stock.
- Une recette = un produit fabriqué (référence + quantité par fabrication) et jusqu'à 12 ingrédients (références du stock + quantités).
- **Fabriquer** : on indique le nombre de fabrications ; les ingrédients sont retirés du stock et le produit fabriqué est ajouté, en une seule opération « tout ou rien » (s'il manque un ingrédient, rien ne bouge).
- Le produit fabriqué entre au **coût total des ingrédients** (coût moyen pondéré) : la valeur du stock est conservée et la comptabilité n'enregistre ni gain ni perte. Les mouvements restent visibles dans la fiche de chaque produit.
- Pas de fabrication automatique à la vente : on fabrique à la main depuis la recette.

## Demandes de service (blocs contre récompense)
Une entreprise peut demander des blocs aux joueurs : fiche de l'entreprise → **Services** → **Demander un service** (portail web aussi).
1. Le **patron ou un gérant** (droit « Gérer les finances ») cherche un objet parmi **tous les objets du serveur** (blocs, minerais, lingots, nourriture… vanilla et mods ; on cherche par nom anglais ou identifiant : `oak log`, `iron`, `citizenchasse`...), puis indique la **quantité**, la **récompense** en écus et une précision facultative.
2. La demande apparaît pour tous les joueurs dans **Services demandés** (menu principal). Un joueur l'**accepte** (3 services en cours maximum par joueur ; il peut **abandonner**, la demande redevient ouverte). On ne peut pas accepter sa propre demande.
3. Le joueur **apporte les blocs au patron** en main propre. Le patron appuie sur **Valider** : un **virement de la caisse de l'entreprise vers le compte du joueur** est fait, le joueur est prévenu. Le patron peut aussi **Annuler** une demande ouverte ou acceptée. Le patron ne peut pas valider son propre service.
- Le mod **ne contrôle pas l'inventaire** : c'est le patron qui confirme avoir reçu les blocs.
- La **caisse doit couvrir toutes les récompenses promises** (demandes ouvertes + acceptées) au moment de publier. Si la caisse est vide ou si le compte du joueur est plein (compte basique à 2000 écus) au moment de valider, le paiement est refusé et la demande reste « acceptée » : on peut revalider après avoir réglé le problème.
- Comptabilité : le virement est classé en « 607 Achats et services » dans le journal et le compte de résultat. Ce n'est pas un salaire (non imposé comme tel).
- Limites : 30 demandes en cours par entreprise, 100 000 blocs par demande. Les noms de blocs sont affichés en anglais (le serveur n'a pas les fichiers de langue).


## Académie (emblème ACA)

Une entreprise active à l'emblème `ACA` est une Académie. Tous ses employés sont professeurs ; les autres joueurs n'ont pas accès à `/professeur`.

- **Écran** : `/professeur`, le bouton « Académie » du menu principal ou de la fiche de l'entreprise, et le panneau web (port 30039).
- **Élèves** : ajoutés par nom RP ou numéro de hibou. Un employé de l'Académie ne peut pas être élève.
- **Maisons** : 3 au maximum, créées par les professeurs (nom + couleur #RRGGBB). Supprimer une maison laisse ses élèves sans maison.
- **Points de maison** : donnés ou retirés par les professeurs avec une raison, pour un ou plusieurs élèves. Chaque maison concernée reçoit le montant une fois ; chaque élève cité le voit dans son suivi. L'annonce part dans le chat et dans un bandeau en haut de l'écran de tous les joueurs (sous « Le saviez-vous ? »), avec une sonnette.
- **Parchemins** : `/professeur <élève> [nombre]` ou le bouton « Parchemins ». L'élève doit être connecté et Citizen Compétences installé : il dépose ses parchemins dans son panneau de compétences, 100 parchemins = 1 point de compétence.
- **Historique** : toutes les actions des professeurs (points, parchemins, maisons, élèves).

## Robes de l'Académie

- Un élève ajouté à l'Académie reçoit une **robe grise** (sans maison). Elle se met à la place du plastron si celui-ci est libre, sinon elle va dans l'inventaire.
- Quand on lui donne une maison, la robe grise est retirée de son inventaire et remplacée par celle de la maison : **Renard Ardent** (rouge), **Hibou Lunaire** (bleue), **Cerf d'Ambre** (orange). La robe est choisie d'après le nom de la maison, ou à défaut sa couleur (rouge, bleu, orange) ; sinon elle reste grise.
- Un joueur déconnecté reçoit sa robe à sa prochaine connexion. L'élève garde sa robe en quittant l'Académie.
- Les robes ne protègent pas et couvrent tout le corps, jusqu'aux pieds. Ce sont de nouveaux objets : le serveur **et** les joueurs doivent avoir Citizen Economy 0.4.4.
- Avec Citizen Métiers 1.15.0 ou plus, les élèves peuvent exercer **tous les métiers**.
