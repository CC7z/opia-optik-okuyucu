# Opia Optik Okuyucu & İstatistik Platformu (TÜBİTAK 2204-A)

Opia TÜBİTAK 2204-A öğrenci anketi (27 soru / 134 kutucuk) için **taranmış kâğıt** ve **kamera fotoğrafı** destekli optik okuyucu, **Google Forms** içe aktarıcı ve istatistiksel analiz platformu.

## 1. Android APK (Çevrimdışı)

`android/` klasörü aynı web arayüzünü ve kalibre edilmiş OMR motorunu **Kotlin + OpenCV 4.10.0 + Android PdfRenderer + SQLite** ile tamamen çevrimdışı çalışan yerel bir Android uygulamasına paketler.

- APK dosyaları her `main` push işleminde **GitHub Actions** (`.github/workflows/build-apk.yml`) ile otomatik derlenir.
- **Releases** sayfasından veya **Actions → opia-optik-okuyucu-apk** çıktısından doğrudan indirilebilir.

## 2. Masaüstü / Web Sunucu (Python + FastAPI)

```bash
pip install -r requirements.txt
python3 run.py
```

Ardından `http://localhost:8000` adresini açın.

## Özellikler

- **Optik Okuma:** JPG, PNG, WebP, TIFF ve çok sayfalı PDF; `SIFT + USAC_MAGSAC` + Band-1 eğrilik düzeltmesi; `9×9` kendi kendini ortalayan iç çekirdek puanlaması; tıklanabilir 134 kutucuklu SVG doğrulama katmanı ve manuel 4 köşe hizalama.
- **Google Forms İçe Aktarma:** `UTF-8-BOM`, `UTF-8`, `Windows-1254` CSV/TSV, `.csv.zip` ve `.xlsx`; Türkçe bulanık sütun eşleştirme, Likert etiket dönüşümü ve tekrar kayıt engelleme.
- **İstatistik ve Dışa Aktarma:** Kısım 1 demografi, Kısım 2 alt boyut (`A–D`) ve yığılmış Likert grafikleri, SUS (`0–100`, Bangor notu, histogram), ters kodlanmış Cronbach Alfa (`α`), çapraz tablolar ve 5 sayfalı `.xlsx` / `.csv` / `.json` dışa aktarma.
