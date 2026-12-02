# صاروخ SSS — SSS ROCKET: تنزيل الفيديو والصوت من مواقع كثيرة

تطبيق بواجهة عربية (RTL) يُثبَّت على الشاشة الرئيسية كأي تطبيق (PWA)، وخلفه خادم Python
يستخدم **yt-dlp** (يدعم آلاف المواقع) و**ffmpeg** (للدمج والتحويل إلى MP3).

## الميزات
- بحث (YouTube / SoundCloud) **أو** لصق أي رابط ← نافذة اختيار الصيغة: موسيقى (M4A، MP3 بـ 128/192/320) وفيديو (240p … 4K) مع الحجم التقديري.
- التقاط تلقائي للرابط المنسوخ (شريط «رابط منسوخ») + **المشاركة من أي تطبيق** (Share ← صاروخ SSS) بعد التثبيت.
- تنزيلات متوازية مع شريط تقدّم وسرعة ووقت متبقٍّ، إلغاء وإعادة محاولة.
- مكتبة ملفات: تشغيل داخل التطبيق (فيديو/صوت)، حفظ، حذف، تصفية (الكل / فيديو / موسيقى).
- إعدادات: مجلد التنزيل، الجودة والصيغة الافتراضية، عدد التنزيلات المتوازية، تحديث المحرك بضغطة.

## التشغيل على الحاسوب (Windows / macOS / Linux)
```bash
pip install -r requirements.txt     # flask + yt-dlp
# ثبّت ffmpeg:  winget install ffmpeg  |  brew install ffmpeg  |  sudo apt install ffmpeg
python server.py
```
افتح http://localhost:8787

للوصول من هاتفك على نفس الشبكة: `python server.py --host 0.0.0.0` (يُولَّد رمز وصول ويُطبع في الطرفية؛ افتح الرابط المطبوع مرة واحدة على الهاتف).
> ملاحظة: ميزة التثبيت/المشاركة في Chrome تتطلب HTTPS أو localhost. على الشبكة المحلية استخدم نفق HTTPS (مثل `cloudflared` أو `tailscale serve`) إن أردت التثبيت من الهاتف.

## التشغيل على أندرويد مباشرة (Termux)
```bash
pkg update && pkg install python ffmpeg
pip install flask yt-dlp
termux-setup-storage
python server.py          # المجلد الافتراضي: ~/Downloads/Grabit — غيّره إلى ~/storage/downloads/Grabit من الإعدادات
```
افتح `http://localhost:8787` في Chrome ← ⋮ ← **تثبيت التطبيق / إضافة إلى الشاشة الرئيسية**.
بعد ذلك يظهر صاروخ SSS في قائمة «مشاركة» لأي تطبيق (يوتيوب، فيسبوك، X…).

## تطبيق أندرويد (APK) — بلا Termux
يُبنى تلقائيًا على GitHub Actions عند كل تعديل ويُنشر في
[Releases ← nightly](https://github.com/hald2020aa-hue/nn7/releases/tag/nightly).
- هاتف حديث (64-bit): نزّل `app-arm64-v8a-debug.apk` (≈60MB). الهواتف القديمة: `armeabi-v7a`. الشامل `universal` (≈200MB) يعمل على الجميع.
- فعّل «التثبيت من مصادر غير معروفة» ثم ثبّت الملف. يتطلب Android 10+.
- المحرك (yt-dlp + ffmpeg) مضمَّن داخل التطبيق، والملفات تُحفظ في **التنزيلات/Grabit**.
- **المتصفح الداخلي:** اضغط أي موقع في الشاشة الرئيسية ← تصفّح ← زر «⬇ تنزيل» العائم يلتقط رابط الصفحة.
- **المشاركة:** من أي تطبيق اختر مشاركة ← صاروخ SSS.
- الكود في `android/` (Kotlin)، ويعيد استخدام واجهة `static/` نفسها عبر خادم محلي داخل التطبيق يطابق `server.py`.
- النسخة تجريبية (توقيع debug)، ولم تُختبر بعد على جهاز حقيقي.

## البنية
```
server.py            خادم Flask: /api/info /api/search /api/download /api/jobs /api/files /api/settings
static/              الواجهة: index.html, style.css, app.js, sw.js, manifest.webmanifest
android/             تطبيق أندرويد (Kotlin) + Gradle
tests/               test_api.py (12 اختبارًا)، fake_yt_dlp.py (محرك وهمي)، run_demo.py
```
تشغيل الاختبارات (بلا شبكة): `python tests/test_api.py`

## الأمان
- الخادم يستمع على `127.0.0.1` افتراضيًا؛ عند فتحه للشبكة يُفرض رمز وصول.
- تُقبل روابط http/https فقط (لا `file://`)، وتُحمى مسارات الملفات من الخروج عن مجلد التنزيل.

## تنبيه قانوني
نزّل فقط المحتوى الذي تملكه أو الذي يسمح صاحبه بتنزيله، والتزم بشروط استخدام كل موقع وقوانين بلدك.
المحتوى المحمي بـ DRM (مثل Netflix وSpotify) غير مدعوم.
