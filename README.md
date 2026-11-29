# VDM – Fast Video Downloader

App ya Android (lugha ya Kiingereza) inayodownload **video, MP3 na faili lolote**, yenye player yake, **Private vault**
iliyosimbwa (encrypted) na Junk Cleaner ya kweli. Jina kwenye simu: **VDM**.
(Zamani iliitwa SwiftLoad, kisha VidSaver. Jina la package bado ni `com.swiftload.app` ili matoleo mapya yasakinike juu ya ya zamani.)

## Inafanya nini
- **Share → VDM**: kwenye TikTok, Instagram, Facebook, X, Chrome, WhatsApp n.k. bonyeza *Share* kisha **Download with VDM**.
- **Vichupo 4**: **Home** · **Play** · **Private** 🔒 · **Settings** (dark theme, rangi ya chungwa #F2A541).
- **Home**: bandika link, au bonyeza site: TikTok, Facebook, Instagram, X, Threads, Pinterest, Vimeo, Dailymotion,
  SoundCloud, Likee, Google. Site inafunguka ndani ya app na kitufe cha **Download video (N)**.
- **YouTube haitumiki**: link za YouTube zinakataliwa kila mahali ("YouTube downloads are not supported.").
- **Kasi kama IDM**: faili linagawanywa vipande 2–6, na mtandao ukikatika inaendelea ilipoishia. Download later / usiku / Wi-Fi.
- **Site haipatikani** (DNS, timeout, 403/451): ujumbe wa kirafiki + Retry / Copy link; mtandao ukibadilika (au VPN ikiwashwa)
  inajaribu tena mara moja yenyewe. Chip ya "VPN on" inaonekana VPN ikiwa imewashwa. (App yenyewe haina VPN wala proxy.)
- **Play**: gridi ya safu 2, chips All / Videos / Music / Files, player ya video na muziki.
- **Private**: PIN ya tarakimu 4–6 (+ fingerprint), swali la usalama la kubadilisha PIN, inajifunga app ikifungwa au
  baada ya dakika 1. Mafaili yamesimbwa kwa AES-256-GCM (ufunguo uko kwenye Android Keystore) ndani ya app tu —
  hayaonekani Gallery wala Files. Screenshots zimezuiwa.
  - **Kuhamisha kweli**: download za VDM zinahamia moja kwa moja. Picha/video za gallery zinanakiliwa, kusimbwa,
    kukaguliwa (ukubwa + zinafunguka), kisha asili inafutwa (Android 12+: ruhusa ya "Media management" mara moja;
    vinginevyo uthibitisho mmoja kwa mafaili yote). **Move out** inarudisha faili kwenye folda yake ya asili.
  - **Vichupo**: Photos · Videos · Audio · Documents · Other (kila kimoja na idadi). Picha: zoom + swipe;
    video/sauti: player; PDF: PdfRenderer; mengine: "Open with…".
  - **Albums**: New album, cover, idadi, Add/Move/Remove, Rename, Delete (ufute mafaili au uyarudishe "All").
    Taarifa za albums ziko ndani ya index iliyosimbwa tu.
  - Download to Private, Share, sort, multi-select, Backup / Restore (.zip yenye password, pamoja na albums).
  **Ukiifuta app, mafaili ya Private yanafutika — tumia Backup.**
- **Matangazo (AdMob)**: banner Home/Play, native ndani ya orodha, interstitial baada ya download (max 1 kila dakika 3),
  app-open baada ya saa 4+, "No ads for 1 hour". Ndani ya Private: banner kwenye skrini ya PIN tu na interstitial moja
  kabla vault haijafunguka (max 1 kila dakika 5). IDs zote ziko `AdsManager.kt` (sasa ni TEST IDs za Google).
- Privacy policy: `docs/privacy.html`.

## Jinsi ya kupata APK
1. Nenda tab ya **Actions** ya repository hii — kila push inaanzisha build.
2. Ikimaliza, fungua build hiyo, shusha chini kwenye **Artifacts** → download **VDM-APK**.
3. Ndani kuna APK 3. Simu nyingi za kisasa zinahitaji **`app-arm64-v8a-release.apk`**.
   APK zote zimesainiwa kwa ufunguo mmoja (`app/swiftload.jks`), kwa hiyo matoleo mapya yanasakinika kama update.

## Muundo wa code
| Faili | Kazi |
|---|---|
| `MainActivity.kt` | Vichupo 4, dialog ya Exit, FLAG_SECURE kwenye Private |
| `DownloadFragment.kt` | Home: link, site buttons, downloads zinazoendelea, chip ya VPN |
| `BrowserActivity.kt`, `MediaSniffer.kt` | Browser ndani ya app, "videos found" sheet |
| `ShareActivity.kt` | Pop-up ya Share (Video / MP3 / Download to Private) |
| `Blocklist.kt` | Uzuiaji wa YouTube (unit tests: `BlocklistTest`) |
| `Downloaders.kt`, `DownloadService.kt`, `Scheduler.kt` | Downloader ya vipande vingi + yt-dlp, background, ratiba |
| `NetworkWatch.kt` | "Can't reach site", auto-retry mtandao ukibadilika, VPN chip |
| `LibraryFragment.kt`, `PlayerActivity.kt`, `PlaybackService.kt` | Play tab (gridi) na player |
| `Vault.kt`, `VaultCrypto.kt`, `VaultLock.kt`, `VaultFragment.kt`, `VaultViewerActivity.kt` | Private vault |
| `AdsProvider.kt`, `AdsManager.kt` | Matangazo (AdMob + UMP consent) |
| `SettingsFragment.kt`, `JunkCleaner.kt`, `CleanerActivity.kt` | Settings, Junk Cleaner |
| `Storage.kt`, `FolderMove.kt` | Download/VDM (na kuhamisha kutoka Download/SwiftLoad au Download/VidSaver) |

## Kumbuka
- Engine ya video ni **yt-dlp** (Unlicense) kupitia youtubedl-android (GPL-3.0). Ukiichapisha app, code inapaswa kufuata GPL-3.0.
- Kabla ya kuchapisha: badilisha TEST IDs za AdMob kwenye `AdsManager.kt` **na** `AndroidManifest.xml` kuwa zako.
- Download tu maudhui unayomiliki au uliyoruhusiwa kuyapakua.
