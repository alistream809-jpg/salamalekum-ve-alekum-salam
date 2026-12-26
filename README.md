# LensCam

## APK alma (GitHub)
1. GitHub'da yeni bir depo aç.
2. Bu klasörün İÇİNDEKİ her şeyi yükle. `.github` klasörü gizlidir, onu da yüklediğinden emin ol.
3. Actions sekmesi > Build APK > yeşil tik olunca LensCam-apk dosyasını indir, zip'ten çıkar, kur.

Her derleme farklı bir debug imzası kullanır: yeni sürümü kurmadan önce eskisini kaldır.

## Özellikler
Foto (en yüksek çözünürlük, Canlı Foto kapalıyken), Canlı Foto (Google Motion Photo),
video 4K/1080p/720p ve 24/30/60 fps (yalnızca telefon destekliyorsa), ağır çekim,
hızlandırılmış, portre/HDR/gece (telefon CameraX Extensions destekliyorsa), 0.5x-3x zoom,
dokunarak odak, ön kamera aynalama, galeri (paylaş, sil, Canlı Foto için basılı tut).

## Sınırlar
- Panorama yok.
- H.265 seçimi yok: kodlayıcıyı CameraX seçer.
- Ağır çekim çoğu telefonda 60 fps kaydın 2x yavaşlatılmasıdır (sessiz).
- 0.5x yalnızca telefon ultra geniş lensi ana kameranın zoom'una bağladıysa görünür.
- Canlı Foto açıkken kamera (izin varsa mikrofon da) sürekli geçici tampon kaydeder.
