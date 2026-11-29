# MyDebug Config Management

Uygulamayı yerelde çalıştırırken okuduğu config klasörünü hazırlayan IntelliJ IDEA eklentisi (ve küçük bir komut
satırı aracı).

Bir config deposundan **ortam** ve **sunucu** seçersiniz; eklenti ilgili dosyaları toplar, `{{ANAHTAR}}` yer
tutucularını PAM kasasından doldurur, yerel ezmelerinizi uygular ve sonucu hedef klasöre yazar.
Kaynak depo yalnızca okunur; yazma hedefi deponun içinde olamaz.

[English](README.md)

[▶ Tanıtım videosu (1:59)](https://mustafaergan.github.io/configmanagement/tr.html)

![Her ayar kaynağıyla birlikte](docs/screenshots/1-resolved.png)

## Diğer editörler

Aynı araç **VS Code**
([Marketplace](https://marketplace.visualstudio.com/items?itemName=optona.mydebug-config-management), [`vscode/`](vscode/README.md),
TypeScript, Java gerekmez) ve **Eclipse**
([Eclipse Marketplace](https://marketplace.eclipse.org/content/mydebug-config-management), `eclipse/`,
Tycho ile derlenir, `core` kütüphanesini içine alır; kurulum için güncelleme sitesi
`https://mustafaergan.github.io/configmanagement/eclipse/`, Java 21 gerekir) için de var. Derleme:

    cd vscode && npm install && npm run compile && npm test && npm run package
    ./gradlew :core:jar && cd eclipse && mvn clean verify   # güncelleme sitesi eclipse/*.site/target altında

## Beklenen depo düzeni

    <kök>/<ortam>/<common>/*      ortak dosyalar
    <kök>/<ortam>/<sunucu>/*      sunucuya özel dosyalar (aynı ad iki yerde varsa bu kazanır)

Çıktı düzdür: `<uygulama klasörü>/<config alt yolu>/<dosya>`.
Hiçbir şey koda gömülü değildir: kök klasör, hariç klasörler, hedef yol ve JVM özelliği adı ayarlardan gelir.

## Özellikler

- **Kasaya tek istek** — farklı yer tutucuların hepsi tek GET ile çözülür, ayarlanabilir süre önbellekte tutulur.
- **Elle değer** — kasa yoksa *Manual JSON* seçip `{"DB_PASSWORD": "gizli"}` gibi bir JSON yapıştırın; yer
  tutucular oradan dolar. JSON ayar dosyasında değil, IDE'nin parola deposunda saklanır. Komut satırında
  `--values <dosya.json>`.
- **Korumalı dosyalar** — korumalı dosya hiç açılmaz, hiç yazılmaz; elle düzenlediğiniz yerel dosyalar korunur.
- **Ezmeler** — tablodan ya da `KEY=VALUE` dosyasından anahtar bazlı ezme; bilinmeyen anahtar sessizce eklenmez,
  uyarı verilir.
- **Önce önizleme** — onaylamadan hiçbir şey yazılmaz; satıra çift tıklayınca mevcut dosyayla fark açılır.
- **Bayt düzeyinde çıktı** — yalnızca eşleşen `{{...}}` aralığı ve ezilen değerler değişir. CRLF/LF, girinti ve satır
  sonu boşlukları korunur, BOM eklenmez, XML dosyaları ayrıştırılmaz. Dosya önce geçici dosyaya yazılır, yerine
  taşınır ve geri okunarak doğrulanır.
- **Eksik anahtar görünür kalır** — kasada olmayan (ya da boş) anahtar boş yazılmaz, yer tutucu olarak kalır.
- **Çalıştırma yapılandırmaları** — program argümanlarına `--config dev` ya da `--config dev:dev02` ekleyin
  (isteğe bağlı `--no-pam`, `--refresh`). Config yazılır, `-D<özellik>=<uygulama klasörü>` eklenir ve bu argümanlar
  uygulamaya geçmeden temizlenir.
- **Branch** — *Refresh / Branch…* fetch yapar, aramalı listeden branch seçtirir, seçileni çeker (yalnızca
  fast-forward) ve değişen ayarları listeler. Bulunduğunuz branch'i seçerseniz yalnızca son commit'ler çekilir.

Öncelik: korumalı dosya (hiç açılmaz) → depo değeri → kasa → ezme tablosu → ezme dosyası.

## Kullanım

1. *Settings | Tools | MyDebug Config Management*: kasa adresi (token dahil, tek parça), veri alanı adı, zaman
   aşımları, önbellek. *Test Connection* gelen anahtar adlarını listeler.
2. *Settings | Tools | MyDebug Config Management | Repository and Target*: kök klasör (ya da Git adresi ve indirme
   yeri), hariç klasörler, uygulama klasörü, config alt yolu, JVM özelliği adı, korumalı dosyalar, ezmeler.
3. *MyDebug Config* araç penceresi: ortam ve sunucu seçip *Resolve and Write*.

## Derleme

    ./gradlew :core:test            # çekirdek testleri
    ./gradlew :plugin:buildPlugin   # plugin/build/distributions/configmanagement-<sürüm>.zip
    ./gradlew :plugin:verifyPlugin  # en eski desteklenen ve yerel IDE'ye karşı Plugin Verifier
    ./gradlew :core:installDist     # core/build/install/mydebug-config/bin/mydebug-config

Derlemek için JDK 21 gerekir. IntelliJ IDEA 2025.1 ve sonrasıyla uyumludur.

Kurulum: *Settings | Plugins | ⚙ | Install Plugin from Disk…* ile zip dosyasını seçin.

## Ekran görüntüleri

![Yazmadan önce önizleme](docs/screenshots/2-preview.png)

![Hedefteki mevcut dosyayla fark](docs/screenshots/3-file-diff.png)

![İki branch arasında değişen ayarlar](docs/screenshots/4-branch-settings-diff.png)

![Depo, hedef, korumalı dosyalar ve ezmeler](docs/screenshots/5-settings.png)

![Kasa yerine elle girilen JSON değerleri](docs/screenshots/6-manual-json.png)

![Bulunulan branch çekilince değişen ayarlar](docs/screenshots/7-pull-settings-diff.png)

## Lisans

Apache-2.0
