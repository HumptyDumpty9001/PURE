<img src="site/icons/icon-192.png" width="96" align="right" alt="">

# PureAlarm

Web-App (PWA) fürs Handy, die die Preise von **Pure Encapsulations** in allen Online-Apotheken und Shops mit **Versand nach Österreich** vergleicht und Alarm schlägt, wenn deine Produkte im Angebot sind. Aufgebaut nach dem Vorbild von [BierAlarm](https://github.com/Urtyp50/BierAlarm).

## Was es kann

| | |
|---|---|
| **Quelle** | [medizinfuchs.at](https://www.medizinfuchs.at), Österreichs Preisvergleich für Apotheken, gefiltert auf „Versand nach Österreich“ (rund 20–25 Shops, z. B. Shop-Apotheke.at, apotheke.at, Pharmeo AT, Paul Pille, bio-apo.at, Servus!Apotheke …) |
| **Produkte** | das ganze Sortiment, das medizinfuchs.at unter Pure Encapsulations führt (über 300 Packungen), jede Packungsgröße einzeln |
| **Aktualisierung** | GitHub Actions liest alle 3 Stunden: jedes Mal deine Produkte, dazu die am längsten nicht geprüften, bis ca. 180 Seiten (mehr lässt medizinfuchs.at pro Durchgang nicht zu). Innerhalb eines Tages ist alles frisch. |
| **Kosten** | keine: GitHub Actions und GitHub Pages sind für öffentliche Repos gratis |

- **Alle Preise inklusive Versand** für eine Packung („frei ab X €“ eingerechnet)
- **Bestpreis** jeder Packung mit Shop, Versandkosten, Lieferzeit und Preis pro Kapsel; aufgeklappt alle Shops mit Link und der Preisverlauf der letzten 60 Tage
- **Rabatt** gegenüber dem UVP (unverbindlicher Verkaufspreis des Herstellers)
- **Meine Produkte**: Suchbegriffe (voreingestellt: *Curcumin, Magnesium Citrat, Calcium Citrat, L-Lysin, B-Complex plus*; ein Suchbegriff passt, wenn alle seine Wörter im Produktnamen vorkommen) oder ☆ bei einer bestimmten Packung. In den Einstellungen ergänzen oder entfernen.
- **Alarm „Im Angebot“**, wenn
  - ein Produkt mindestens **X % unter dem UVP** liegt (Gesamtpreis inkl. Versand, einstellbar in 5-%-Schritten, Standard 35 %; wahlweise nur für meine Produkte oder für alle), oder
  - eines meiner Produkte **mindestens 2 % billiger als am Vortag** ist oder so billig wie **seit 60 Tagen nicht mehr** (Preissturz-Alarm)
- **Benachrichtigung** (🔔 antippen und erlauben): beim Öffnen der App, wenn es neue Treffer gibt; jede Kombination aus Produkt und Preis nur einmal
- Filter nach Shop, Sortierung nach Rabatt, Preis, Preis pro Stück oder Name, Suche
- funktioniert offline mit den zuletzt geladenen Preisen; Einstellungen bleiben nur im Browser

## Einrichten (einmalig, ca. 5 Minuten)

1. Auf GitHub ein **neues öffentliches Repository** anlegen, z. B. `PureAlarm`, und den Inhalt dieses Ordners hochladen (*Add file → Upload files*, oder per `git push`).
2. *Settings → Pages → Build and deployment → Source:* **GitHub Actions** wählen.
3. *Actions → Web-App (PWA) → Run workflow* starten. Der erste Lauf dauert ca. 10–15 Minuten (jede Produktseite wird einmal gelesen); danach reichen ca. 5 Minuten, weil Produktdaten eine Woche lang gemerkt werden.
4. Die App liegt dann unter **`https://<dein-github-name>.github.io/PureAlarm/`**.

### Aufs Handy legen

- **iPhone/iPad:** Link in **Safari** öffnen → Teilen → *Zum Home-Bildschirm*. Benachrichtigungen gehen am iPhone nur aus der Home-Bildschirm-App (ab iOS 16.4): App öffnen, 🔔 antippen, erlauben.
- **Android:** Link in **Chrome** öffnen → ⋮ → *Zum Startbildschirm hinzufügen* bzw. *App installieren*, dann 🔔 antippen.

> [!NOTE]
> Die App rechnet am Handy, ohne Server. Darum prüft sie beim **Öffnen** (und wenn sie länger als 3 Stunden im Hintergrund war) und benachrichtigt dann. Echte Push-Nachrichten bei geschlossener App gibt es nicht.

## Android-App (APK)

Die APK braucht **weder GitHub noch einen Server**: Sie liest die Preise selbst von medizinfuchs.at und zeigt sie in derselben Oberfläche wie die Web-App.

- **Erster Start:** die App liest alle Produkte (ca. 10–15 Minuten, am besten im WLAN; die App darf dabei geschlossen sein). Oben steht, wie weit sie ist.
- **Danach im Hintergrund alle 6 Stunden:** im WLAN etwa einmal am Tag alle Produkte, über mobile Daten nur deine Produkte (wenige 100 KB). Produktseiten werden nur einmal pro Woche neu gelesen.
- **Benachrichtigung** auch bei geschlossener App, sobald eines deiner Produkte im Angebot ist (gleiche Regeln wie oben)
- ↻ liest sofort alle Preise neu

**Installieren:** `PureAlarm-….apk` am Handy öffnen und „Unbekannte Apps installieren“ für den Browser bzw. Dateimanager erlauben. Beim ersten Start Benachrichtigungen erlauben.

**Selbst bauen:** *Actions → Android-App (APK) → Run workflow*; die APK liegt danach unter **Releases**. Oder lokal mit `android/build.sh` (ohne Gradle, direkt mit den Android-Werkzeugen; die Kopfzeilen des Skripts sagen, was es braucht). `android/test/run.sh` testet den Java-Scraper mit denselben Testseiten wie die Python-Tests.

**Signatur:** Damit sich neue Versionen über die alte installieren lassen, ist jede APK mit demselben Schlüssel signiert, `android/purealarm.keystore` (Passwort `purealarm`). Er liegt öffentlich im Repo. Wer das nicht möchte, legt einen eigenen Schlüssel an und hinterlegt ihn als Repository-Secrets `ANDROID_KEYSTORE_BASE64` (die Datei base64-kodiert) und `ANDROID_KEYSTORE_PASSWORD`, Alias `purealarm`:

```bash
keytool -genkeypair -keystore meins.keystore -alias purealarm -keyalg RSA -keysize 2048 -validity 10950
base64 -w0 meins.keystore   # Ausgabe als Secret ANDROID_KEYSTORE_BASE64
```

Nach einem Schlüsselwechsel die alte App einmal deinstallieren.

> [!TIP]
> Damit Android die Hintergrundprüfung nicht schlafen legt: *Einstellungen → Apps → PureAlarm → Akku → Nicht eingeschränkt*.

## Aufbau

```
scraper/medizinfuchs.py   liest Markenliste, Produktseiten und Angebote (nur Python-Standardbibliothek)
scraper/build_data.py     schreibt data/products.json und data/history.json
site/                     die Web-App: index.html, app.js, sw.js, manifest, Icons
android/                  Android-App: Web-App im WebView, eigener Scraper (Scraper.java), Hintergrundprüfung, build.sh
tests/                    pytest mit echten (gekürzten) Seiten von medizinfuchs.at
tools/make_demo.py        Beispieldaten zum Ausprobieren ohne Scraper
tools/make_icons.py       zeichnet die App-Icons
.github/workflows/        pwa.yml (Preise lesen + GitHub Pages), android.yml (APK), tests.yml
```

So liest der Scraper:

1. die Markenliste `/pure-encapsulations.html?params[offset]=1…n` (ca. 50 Produkte pro Seite)
2. jede Produktseite (Name, Packungsgröße, UVP, PZN, Bild, weitere Packungsgrößen); einmal pro Woche
3. pro Packung die Shop-Liste über `POST /ajax_apotheken` mit dem Filter „Versand nach Österreich“
4. Bestpreis, Rabatt und Tagesbestpreis für den Verlauf (120 Tage, über den Actions-Cache bzw. die zuletzt veröffentlichte `history.json`)

Zwischen zwei Anfragen wartet er 1,3 Sekunden (bei „zu vielen Anfragen“ pausiert er bis zu einigen Minuten); nach 35 Minuten hört er auf und behält für den Rest die letzten Preise (in der App mit „Preis nicht aktuell“ markiert).

### Lokal ausprobieren

```bash
python tools/make_demo.py site/data          # Beispieldaten (echte Preise vom 19.12.2026)
# oder echt, dauert ca. 15 Minuten:  python scraper/build_data.py site/data .cache
# zum Testen nur 20 Produkte:        MAX_PRODUCTS=20 python scraper/build_data.py site/data .cache
cd site && python -m http.server 8000         # dann http://localhost:8000
python -m pytest -q
```

## Hinweise

- Preise ohne Gewähr. Inoffiziell, keine Verbindung zu Pure Encapsulations, pro medico, medizinfuchs.at oder den Shops. Gedacht für den Eigenbedarf.
- Einige Packungen ohne UVP (meist Importe mit PZN „16-…“) haben keinen Rabatt-Wert und lösen nur den Preissturz-Alarm aus.
- Ändert medizinfuchs.at den Aufbau seiner Seiten, schlagen die Tests bzw. der Actions-Lauf fehl. Sollte medizinfuchs.at Anfragen aus GitHub Actions blockieren, steht das in `errors` der `products.json` und oben in der App; die letzten Preise bleiben dann sichtbar.
