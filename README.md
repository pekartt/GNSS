# GNSS NTRIP (Android)

Android-app för GNSS-mätning via Bluetooth (BLE) och NTRIP-korrektion (t.ex. SWEPOS), med realtidsomvandling till **SWEREF 99 TM (EPSG:3006)** och höjd i **RH 2000** via Lantmäteriets geoidmodell **SWEN17_RH2000**.

## Funktioner

- **Bluetooth (BLE) GNSS-anslutning:** Skannar och ansluter till BLE UART-mottagare (Nordic NUS, HM-10, u-blox SPS m.fl.), läser NMEA-0183 GGA och skickar RTCM 3-korrektioner tillbaka till mottagaren.
- **NTRIP-klient:** Hämtar tillgängliga mountpoints (sourcetable) från vald NTRIP-caster, skickar GGA-position uppströms och tar emot RTCM 3-korrektioner.
- **SWEREF 99 TM & RH 2000:**
  - Exakt Gauss–Krüger-projektion (SWEREF 99 TM, EPSG:3006).
  - Inbäddad **SWEN17_RH2000**-geoidmodell (Lantmäteriet, CC0) för beräkning av höjd över havet i RH 2000.
- **Löpande medelvärde, kvalitet (DOP) & CSV-export:**
  - Visar löpande medelvärde för Northing, Easting och Höjd (RH 2000) samt lösningstyp (t.ex. RTK Fix, RTK Float, DGNSS) och **HDOP / VDOP / PDOP**.
  - **Reset** nollställer medelvärdena och **Spara** lägger till senaste medelvärdet med datum och UTC-tid i `Documents/GnssNtrip/gnss_positions.csv` (skriver aldrig över befintlig fil).
  - Grafisk cirkel centrerad på senaste medelvärdet med valbar radie (`3 cm`, `10 cm`, `50 cm`, `1 m`, `5 m`, `10 m`, `50 m`).
- **Ortofoto (SWEREF 99 TM):**
  - Hämtar på begäran aktuellt ortofoto via Lantmäteriets avgiftsfria Geotorget STAC-API (*Ortofoto Nedladdning*, Cloud Optimized GeoTIFF med HTTP Range-förfrågningar).
  - Positionsmarkören flyttas löpande efter senaste medelvärdet utan att hämta nya bilder automatiskt.
- **Satellitdiagram (Skyplot):**
  - Polärt satellitdiagram med Zenith (90°) i mitten och horisonten (0°) på yttercirkeln för GPS, GLONASS, Galileo och BeiDou.

## Bygga projektet

Projektet använder Gradle (Android SDK 34, Kotlin, JDK 17/21):

```bash
./gradlew testDebugUnitTest assembleDebug
```

För en signerad release-APK, skapa `keystore.properties` i projektroten (ignoreras av Git):

```properties
storeFile=../keystore/din-keystore.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Kör sedan:

```bash
./gradlew assembleRelease
```

## Datakällor

- **SWEN17_RH2000:** Lantmäteriet (CC0) – inbäddad som `app/src/main/assets/swen17_rh2000.bin`.
- **Ortofoto:** Lantmäteriet Geotorget STAC-API (`https://api.lantmateriet.se/stac-bild/v1`, kräver eget Geotorget-konto med tillgång till *Ortofoto Nedladdning*).
