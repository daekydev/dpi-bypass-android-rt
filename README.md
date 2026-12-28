# Geçit — Android DPI bypass (dpibypass)

Android için **Rust** ile yazılmış, **uygulama bazlı** DPI bypass uygulaması.
Uygulamanın adı **Geçit**'tir (paket adı `dev.dpibypass`, yerel kütüphane
`libdpibypass.so`). Logosu: kalkan içinde yukarı ok, mavi–mor degrade.

Yerel bir VPN servisi (Android `VpnService`) kullanır; trafiği uzak bir sunucuya
göndermez, IP adresinizi değiştirmez. Amaç, DPI (derin paket incelemesi) ile
engellenen Discord, Roblox ve benzeri uygulamalara erişimi açmaktır.

- **Rootsuz mod (varsayılan):** `VpnService` + kullanıcı alanı TCP/IP yığını
  (`ipstack`) + sıradan soketler üzerinde desync (ByeDPI mantığı). Root gerekmez.
- **Root modu (isteğe bağlı):** VPN yuvası kullanılmaz. Rust yerel proxy dinler,
  `iptables`/`ip6tables` REDIRECT kuralları seçili uygulamaların TCP ve UDP/53
  trafiğini oraya yönlendirir. Başka bir VPN uygulamasıyla birlikte kullanılabilir.
- **Uygulama bazlı tünel:** Sadece seçtiğiniz uygulamalar (varsayılan: Discord,
  Roblox) tünele girer. Diğer uygulamalar ve uygulamanın kendisi etkilenmez.

## Nasıl çalışır?

```
Uygulamalar (Discord, Roblox...)
        │  sadece secili uygulamalar
        ▼
Android VpnService TUN  ──►  Rust: tun::TunDevice + ipstack (kullanici alani TCP/IP)
                                      │
                                      ├─ TCP: hedefe bir upstream soket acilir.
                                      │       Ilk payload (TLS ClientHello) desync
                                      │       planina gore gonderilir, sonra veri
                                      │       oldugu gibi aktarilir (proxy yok).
                                      │
                                      └─ UDP: tum UDP akislari (QUIC dahil) aktarilir.
                                         UDP/53: engelli alan adlari DNS-over-HTTPS
                                         ile cozulur (1.1.1.1 / 8.8.8.8),
                                         digerleri telefonun kendi DNS'ine gider.
```

TUNEL yalnizca **IPv4** tasir. Engelli alan adlarinin AAAA (IPv6) sorgularina
bos yanit donulur; boylece uygulamalar IPv6'ya sapip baglanti dongusune girmez.
Desync yalnizca listedeki alan adlarinin SNI'ina uygulanir (`domain_only`).

### Desync stratejileri (bağlantının yalnızca ilk paketi değiştirilir)

| Strateji | Ne yapar | Root? |
| --- | --- | --- |
| `tlsrec` (varsayılan) | TLS ClientHello'yu SNI'ın ortasından **iki geçerli TLS kaydına** böler. Sunucu bunu kabul eder (TLS standardı); DPI ilk kayıtta yarım SNI görür. | Hayır |
| `split` | İlk yazmayı SNI ortasından iki TCP parçasına böler (`TCP_NODELAY`). | Hayır |
| `fake` | Zararsız SNI'lı (`www.microsoft.com`) sahte ClientHello'yu düşük TTL ile gönderir. Sahte paket ağda ölür; aynı bellek sayfası gerçek baytlarla değiştirilir ve TCP yeniden gönderimi gerçek veriyi taşır (ByeDPI'nin Linux sayfa hilesi). | Hayır (Linux/Android) |
| `none` | Desync yok. | — |

Sadece TLS ClientHello paketleri desync edilir; HTTP ve diğer trafik olduğu gibi
geçer. DNS, `tlsrec`/`split`/`fake` ile aynı anda çalışır.

### Otomatik aktivasyon

- **Ana ekran kısayolu (önerilen, arka planda servis yok):** UYGULAMALAR
  panelinde uygulamaları seçin, "Ana ekrana kısayol ekle"ye dokunun ve
  uygulamayı seçin. Kısayola dokununca Geçit önce bağlanır, hemen ardından
  uygulama açılır. Uygulamayı kapatınca bağlantı en geç 1,5 dakika içinde
  kendiliğinden kapanır. Arka planda sürekli çalışan izleyici servis yoktur;
  izin olarak yalnızca bir kez verilen VPN izni kullanılır.
- **Her zaman açık VPN (alternatif, Android'in kendi özelliği):** Ayarlar → Ağ ve
  internet → VPN → Geçit → "Her zaman açık VPN" seçeneğini açın. VPN yalnızca
  seçili uygulamaları kapsadığı için Discord/Roblox açıldığında trafik otomatik
  olarak bypass'tan geçer; diğer uygulamaların trafiği tunel dışında kalır.
  Bağlantı sürekli açık kalır.
- Android, erişilebilirlik izni olmadan başka bir uygulamanın açıldığını
  bildirmez. Bu yüzden normal uygulama simgesine dokununca bağlanmak için ya
  sürekli çalışan bir izleyici ya da erişilebilirlik izni gerekir. Geçit 0.6.0
  bunların ikisini de kullanmaz; kısayol yöntemi arka planda hiç çalışmaz.

## Gereksinimler (derleme)

- Rust (https://rustup.rs) ve Android hedefleri:
  `rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android`
- `cargo-ndk` (`cargo install cargo-ndk`)
- Android SDK + NDK (r25 veya üzeri), `ANDROID_HOME` / `ANDROID_NDK_HOME`
- Gradle 8.x (veya Android Studio ile proje kökünü açın)

## Derleme

```bash
# 1) Rust kutuphanesini uc ABI icin derle ve jniLibs'e kopyala
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o app/src/main/jniLibs build --release

# 2) APK
gradle assembleDebug          # veya assembleRelease
# Cikti: app/build/outputs/apk/debug/app-debug.apk

# Tek komutta ikisi birden:
./scripts/build-android.sh debug
```

Android Studio ile: proje kökünü (bu klasörü) açın; Gradle senkronizasyonundan
önce yukarıdaki `cargo ndk` komutunu çalıştırın. APK'yı telefona kurup uygulamayı
açın.

### GitHub Actions ile APK

`.github/workflows/android.yml` her push'ta (ve Actions sekmesinden elle
başlatınca) üç ABI için Rust kütüphanesini derler, `assembleDebug` ve
`assembleRelease` APK'larını üretir. İndirmek için: Actions → ilgili çalışma →
Artifacts → `dpibypass-apk`. Debug APK imzalıdır ve doğrudan kurulabilir;
release APK imzasızdır (Play Store için kendi anahtarınızla imzalayın).

## Kullanım

1. Uygulamayı açın. Strateji `tlsrec` kalsın (çoğu ISS için yeterli).
2. "Tunellenecek uygulamalar" listesinde Discord / Roblox işaretli gelir.
   (İlk kurulumda kurulu olanlar otomatik işaretlenir.)
3. **Başlat**'a basın; Android VPN izni ister, kabul edin.
4. Discord'u / Roblox'u açın. Durum çubuğunda VPN simgesi görünür; bu trafiğin
   başka bir sunucuya gitmediği anlamına gelir, IP adresiniz değişmez.
5. Durdurmak için **Durdur**'a basın.

Ayarlar:
- **Fake TTL (1-64):** `fake` stratejisinde sahte paketin TTL'i (varsayılan 8;
  çalışmazsa 3–12 arası deneyin).
- **DNS-over-HTTPS:** kapatılabilir.
- **Root modu:** root erişimi varsa VPN yuvası yerine iptables REDIRECT kullanır.

### Strateji seçimi

- Varsayılan `tlsrec` çoğu SNI tabanlı DPI'da çalışır ve gecikme eklemez.
- Engellenmeye devam ederse sırayla `split`, `fake` (TTL 5–10), tekrar `tlsrec`
  deneyin. `split` başarısız olursa `tlsrec`, o da olmazsa `fake`.
- `fake` her bağlantıya ~200 ms'lik TCP yeniden gönderim gecikmesi ekleyebilir;
  bu yüzden ilk tercih değildir.

## Sınırlar

- Bu araç **DPI tabanlı engelleri** (SNI incelemesi, DNS zehirlenmesi, TCP RST
  müdahalesi) aşar. Sunucu IP'sinin tamamen kara listeye alındığı IP engellerinde
  tek başına yeterli olmaz.
-   Sesli sohbet ve oyun trafiği gibi UDP desync edilmez; olduğu gibi aktarılır.
  DNS (UDP/53) ve TCP işlenir.
- VPN modu IPv4 kullanır; IPv6 üzerinden gelen engeller bu modda kapsanmaz.

## Sürüm 0.6.3 — simgeli ve aranabilir uygulama listesi, tam boy kısayol simgesi

- **Tüm uygulamalar:** Uygulama listesi artık simgelerle gelir. Android 11+
  sorgu kısıtı için `QUERY_ALL_PACKAGES` izni eklendi; liste eksik gelmez.
- **Arama:** Liste üstünde "Uygulama ara" kutusu var. Uygulama adı ya da paket
  adına göre süzer.
- **İçten kaydırma:** Liste sabit yükseklikte bir alandır (360 dp) ve kendi
  içinde kayar; sayfa aşağı doğru uzamaz.
- **Kısayol simgesi:** Kısayol simgesi uyarlanabilir bit haritası olarak
  verilir. Başlatıcı artık simgeyi beyaz zemin ve boşluk eklemeden tam boyutta
  gösterir.

## Sürüm 0.6.2 — kısayol simgesi hedef uygulamanın simgesi

- **Kısayol simgesi:** Ana ekrana eklenen kısayol artık Geçit'in simgesi yerine
  seçilen uygulamanın (Discord, Roblox vb.) kendi simgesini gösterir. Hedef
  uygulamanın simgesi 192×192 piksel bir resme çizilir; başlatıcı bu resmi
  kendi simge biçimine göre kırpar. Simge alınamazsa Geçit'in simgesi kullanılır.
- Eski sürümle eklenmiş kısayolların simgesi değişmez; yeni simge için kısayolu
  silip yeniden ekleyin.

## Sürüm 0.6.1 — kısayol çökmesi düzeltmesi, hızlı ayar karosu

- **Ana ekran kısayolu düzeltmesi:** Kısayol isteği artık arka planda yapılır;
  ana iş parçacığı beklemediği için "yanıt vermiyor" hatası oluşmaz. Kısayol
  simgesi kendi paketimizden alınır; başka uygulamanın simge kaynağına bağlı
  kısayol başlatıcıda hataya yol açıyordu.
- **Hızlı ayar karosu:** Bildirim panelini indirince çıkan kısayollara (Wi-Fi,
  mobil veri vb.) "Geçit" karosu eklenebilir. Düzenle → "Geçit" karosunu
  sürükleyip bırakın. Karo bağlıysa durdurur, kapalıysa bağlanır. İlk bağlanmada
  VPN izni yoksa izni sorar. Arka planda sürekli çalışmaz; yalnızca panel
  açıldığında durumu tazeler.

## Sürüm 0.6.0 — arka plan servisi kaldırıldı, kısayolla bağlanma, daha az RAM

- **Kullanım erişimi izleyicisi tamamen kaldırıldı.** Arka planda sürekli
  çalışan ikinci servis, bildirimi ve `PACKAGE_USAGE_STATS` / boot izinleri
  yok artık. Yalnızca VPN servisi çalışır; o da kısayoldan açılınca 90 saniye
  trafik olmazsa kendiliğinden kapanır.
- **Ana ekran kısayolu:** "Ana ekrana kısayol ekle" ile seçili uygulamalar
  için kısayol oluşturulur. Kısayol önce tüneli açar, sonra uygulamayı
  başlatır. Uygulama seçili değilse kısayol uygulamayı VPN'siz açar.
- **RAM: uygulama listesi artık geri dönüşümlü.** Yüzlerce uygulama için her
  satıra ayrı görünüm oluşturan kaydırma görünümü yerine `ListView` kullanılır;
  yalnızca ekranda görünen satırlar bellekte tutulur.
- **RAM: Rust motoru:** Yalnızca tek iş parçacıklı Tokio çalışma zamanı
  kullanılır (`rt-multi-thread` özelliği kaldırıldı), yardımcı iş parçacığı
  sınırı 4'ten 2'ye ve bekleme süresi 30 s'den 5 s'ye indirildi. TCP gönderim
  kuyruğu akış başına 64 KiB'den 32 KiB'ye düşürüldü.
- **R8:** Release derlemesinde kullanılmayan kod ve kaynaklar ayıklanır
  (`isMinifyEnabled`, `isShrinkResources`); JNI sınıfları korunur.
- **Pil:** Boşta uyandırma yok. Bağlantı yalnızca seçili uygulama açıkken
  çalışır; kısayol dışında başlatılırsa elle Durdur'a kadar açık kalır.

## Sürüm 0.5.0 — erişilebilirlik izni kaldırıldı, daha az RAM ve pil

- **Erişilebilirlik servisi kaldırıldı.** Artık erişilebilirlik izni istenmez.
  Otomatik bağlanma, Android'in **Kullanım erişimi** izniyle çalışır (Ayarlar →
  Özel uygulama erişimi → Kullanım erişimi → Geçit). Bu izin yalnızca hangi
  uygulamanın önde olduğunu söyler; ekran içeriğini, yazılanları veya
  dokunmaları göremez.
- **Yeni izleyici servisi (pil dostu):** Öndeki uygulama yalnızca ekran açıkken
  1,5 saniyede bir sorgulanır. Ekran kapanınca sorgu tamamen durur, hiçbir
  uyandırma yapılmaz. Ayarlar ve seçili uygulama listesi bellekte tutulur.
- **Seçili uygulamadan çıkınca tunel kendiliğinden kapanır:** Bağlantı
  otomatik başladıysa ve kullanıcı seçili olmayan bir uygulamaya geçerse tunel
  10 saniye sonra kapanır. Motor arka planda boş yere çalışmaz. Elle başlatılan
  bağlantı etkilenmez.
- **RAM: Rust motoru:** TCP akışı başına okuma tamponu 64 KiB → 16 KiB,
  gönderim kuyruğu 256 KiB → 64 KiB (akış başına ~4 kat az bellek). İlk paket
  tamponu 16 KiB → 4 KiB. DNS önbelleği 128 kayıtta temizlenir. Boşta kalan
  UDP akışları 300 s yerine 120 s sonra kapanır.
- **RAM ve pil: servisler:** VPN bildirimi 5 saniyede bir sayaç için JNI ve
  JSON çağırmayı bıraktı; denetim 15 saniyede bir ve yalnızca motor canlı mı
  diye bakılır. Ana ekran durumu 2 saniyede bir yenilenir. Uygulama seçimi
  anında kaydedilir, böylece otomatik bağlanma Başlat'a basmadan da doğru
  listeyi kullanır.
- Uygulama açılışında (boot) otomatik bağlanma açıksa izleyici yeniden başlar.

## Sürüm 0.4.4 — pil ve kaynak optimizasyonu

- **Erişilebilirlik servisi:** ayarlar ve seçili uygulama listesi her pencere
  olayında okunmaz; servis açılırken bir kez okunur, ayar değişince güncellenir.
  Olay başına yalnızca birkaç bellek karşılaştırması yapılır. `su` ile root
  denetimi 30 saniye önbellekte tutulur.
- **Ana ekran:** durum yenileme yalnızca uygulama ön plandayken çalışır (arka
  planda tamamen durur). Renkli göstergeler ve düğme artık her saniye yeniden
  oluşturulmaz; değişmeyen metinler yeniden yazılmaz. Erişilebilirlik durumu her
  saniye yerine ekran her açıldığında bir kez sorgulanır.
- **VPN servisi:** bildirim 2 saniyede bir değil, yalnızca metin değiştiğinde
  güncellenir (boşta hiç güncellenmez) ve 5 saniyede bir denetlenir. Bildirim
  kanalı ve yönlendirme niyetleri bir kez oluşturulur.
- **Rust motoru:** tek iş parçacıklı çalışma zamanı, en fazla 4 yardımcı
  parçacık; UDP tamponları 64 KiB yerine 2–4 KiB ( akış başına bellek ~30 kat
  azalır); yayın derlemesinde `panic = "abort"`.

## Sürüm 0.4.3 — otomatik bağlanma

- **Otomatik bağlan:** UYGULAMALAR panelindeki yeni anahtar. Açıkken seçili
  uygulamalardan biri öne gelince bağlantı kendiliğinden başlar.
- Uygulamayı izlemek için erişilebilirlik servisi kullanılır. Anahtarı ilk kez
  açtığınızda Geçit sizi erişilebilirlik ayarlarına götürür; oradan Geçit'i açın.
  Servis ekran içeriğini okumaz, yalnızca hangi uygulamanın öne geldiğini görür.
- Durdur'a basıp aynı uygulamada kalırsanız bağlantı yeniden açılmaz; uygulamadan
  çıkıp geri girdiğinizde yeniden bağlanır.
- Root tercihi açıksa ve root varsa root modu, yoksa VPN modu başlatılır.

## Sürüm 0.4.2 — mor-siyah tema ve yeni logo

- **Renk şeması:** koyu mor-siyah zemin (`#0B0810`), mor panel (`#171122`),
  menekşe vurgu (`#8B5CF6`). Yeşil vurgu ve eski renkler kaldırıldı.
- **Yeni logo:** koyu çivit morundan menekşeye geçen yuvarlatılmış kare üzerinde
  beyaz, düz geometrik “G” monogramı. Parlama, gürültü ve ince çizgi yok.
- Uygulama logosu, uyarlanabilir ikon (degrade arka plan + beyaz G ön plan) ve
  bildirim simgesi yeni monogramla uyumlu.

## Sürüm 0.4.1 — bağlantıyı kesme düzeltmesi

- **Durdur çalışmıyordu:** motor kapatılırken havada kalan bir DNS (DoH)
  isteği varsa `stop`, Tokio çalışma zamanının bu görevi bitirmesini sınırsız
  bekliyordu. Bu süre boyunca TUN fd'si kapanmıyor, servis sonlanmıyor ve
  sistemin VPN göstergesi ekranda kalıyordu. Yerel testte 20 saniyelik
  gecikme 50 ms'ye indi.
- Motor kapatma artık en fazla 1,5 saniye bekler; `Runtime::drop` yerine
  `shutdown_timeout(50 ms)` kullanılır. Bekleyen DNS isteği motoru
  engellemez.
- Servis kapanırken önce bildirim kaldırılır ve TUN fd'si kapatılır, sonra
  motor durdurulur. Bildirimdeki **Durdur** ve uygulamadaki **Durdur**
  düğmesi aynı temizleme yolunu kullanır; bildirim eylemi artık temizliği
  `onStartCommand` içinde hemen çalıştırır.
- JVM/JNI testiyle doğrulandı: bekleyen DoH isteği varken `stop` 52 ms,
  yeniden başlatma ve sonraki DoH sorgusu çalışıyor.

## Sürüm 0.4.0 — yeni arayüz ve logo

- **Yeni logo:** koyu zemin üzerinde açık renkli bir kapı kemeri ve içinden
  yukarı çıkan asit yeşili ok. Degrade ve parlama yok; düz, geometrik çizim.
- **Yeni ikon:** uyarlanabilir ikon arka planı koyu (`#0D1015`); eski, yuvarlak
  ve ön plan katmanları `tools/gen_icons.py` ile üretilir.
- **Yeni arayüz:** koyu, sade tasarım; degrade başlık ve gölgeli kartlar
  kaldırıldı. Strateji seçimi açılır menü yerine dört parçalı bir seçim
  çubuğu. Durum paneli, başlat/durdur düğmesi ve bölüm başlıkları yenilendi.
- Bildirim simgesi yeni logoyla uyumlu.

## Sürüm 0.3.1 — çökme düzeltmesi

- **DoH köprüsü çökmesi:** Rust motoru `DohBridge.post` çağrısını kendi iş
  parçacığından JNI ile yapıyordu. Android'de `FindClass` uygulama sınıflarını
  bu iş parçacığında bulamaz; oluşan Java istisnası temizlenmediği için ART
  süreci sonlandırıyordu (uygulama her DNS sorgusunda çöküp yeniden
  başlıyordu). Artık `DohBridge` sınıfı ve `post` yöntemi Java iş parçacığında
  bir kez çözülüp önbelleğe alınıyor; her JNI hatasından sonra bekleyen
  istisna temizleniyor.
- Yerel TUN uçtan uca testi ve JNI DoH testi ile doğrulandı (normal yanıt,
  Java istisnası sonrası çalışmaya devam, AAAA bastırma, durdurma).

## Sürüm 0.3.0 — kararlılık düzeltmeleri

- Uygulama seçimi düzeltildi: Android izin verilen ve yasaklanan uygulama
  listelerini birlikte kabul etmez; önceki sürümde `addAllowedApplication`
  sessizce hata veriyor ve tüm trafik tünelleniyordu.
- Sanal IPv6 rotası kaldırıldı, engelli alan adlarında AAAA yanıtları
  bastırılıyor (Roblox'ta IPv6 kaynaklı kopma döngüsü).
- UDP/443 (QUIC) artık atılmıyor, aktarılıyor; Roblox/Discord varlık yüklemesi
  takılmıyor.
- DNS: tünel DNS'i telefonun kendi çözümleyicisi; engelli alan adları DoH.
- Desync yalnızca listedeki alan adlarına uygulanıyor; listede olmayan TLS
  bağlantıları bozulmuyor.
- Motor izleme (watchdog): Rust motoru beklenmedik şekilde durursa servis
  bağlantıyı 4 saniye içinde kendisi yeniden başlatır. Rust panikleri artık
  tüm uygulamayı kapatmıyor (`panic = "abort"` kaldırıldı).
- Root modu, cihazın `iptables`/`ip6tables` ve `-m owner` desteğine bağlıdır;
  bazı ROM'larda `iptables-nft` farkı nedeniyle kural eklenemeyebilir (hata
  durumunda VPN modunu kullanın).
- Root modunda engelli olmayan alan adlarının DNS'i `1.1.1.1:53`'e (fallback)
  iletilir; VPN modunda sorgu, uygulamanın kendi DNS sunucusuna gider.
- VPN modu aynı anda tek VPN yuvası kullanır; başka bir VPN uygulaması
  başlatılırsa Android bu servisi durdurur (`onRevoke`).

## Testler

Rust çekirdeği platform bağımsız test edilir (Android'e özel JNI katmanı dahil
derlenir):

```bash
cargo test
```

Kapsam: TLS ClientHello/SNI ayrıştırma, TLS kayıt bölme, SNI yeniden yazma,
desync planları (`tlsrec`, `split`, `fake`), TCP relay'in uçtan uca çalışması
(gerçek soketlerle, iki TLS kaydı ve aynı el sıkışma baytları doğrulanır),
DoH + önbellek, alan adı filtresi, yapılandırma doğrulama, DNS yardımcıları.

## Proje yapısı

```
src/                 Rust kütüphanesi (libdpibypass.so)
  lib.rs             modüller + log
  tls.rs             ClientHello / SNI, rewrite_sni, TLS kayıt bölme
  desync.rs          tlsrec / split / fake planları + düşük TTL'li gönderim
  engine.rs          ipstack TCP/UDP akışları, desync uygulama, DoH, istatistik
  tun.rs             TUN fd için AsyncRead/AsyncWrite
  dns.rs             DNS sorgu ayrıştırma, TTL, kısaltılmış yanıt
  config.rs          JSON yapılandırma, alan adı eşleştirme
  root_proxy.rs      root modu: SO_ORIGINAL_DST + yerel DNS (Linux/Android)
  jni_bridge.rs      JNI: startVpn / startRoot / stop / stats / DoH köprüsü
  synth.rs           testler için sentetik ClientHello
app/                 Android uygulaması (Kotlin, bağımlılıksız)
  src/main/AndroidManifest.xml
  src/main/java/dev/dpibypass/
    MainActivity.kt        arayüz (strateji, uygulama listesi, TTL, DoH, root)
    BypassVpnService.kt    VpnService + foreground servis + mod yönetimi
    NativeBridge.kt        Rust JNI bildirimleri
    DohBridge.kt           HTTPS POST (application/dns-message)
    RootManager.kt         su + iptables/ip6tables kuralları
    ConfigJson.kt          Rust'a giden JSON yapılandırma
    Prefs.kt               ayarlar
scripts/build-android.sh   Rust + Gradle derleme
tools/gen_icons.py         logo ve ikon üretici (Pillow)
Cargo.toml, build.gradle.kts, settings.gradle.kts, app/build.gradle.kts
```

## Lisans

Proje kodu MIT. Kullanılan kütüphaneler: `ipstack` (Apache-2.0), `tokio` (MIT),
`jni` (MIT/Apache-2.0), `libc` (MIT/Apache-2.0), `serde`/`serde_json`
(MIT/Apache-2.0).
