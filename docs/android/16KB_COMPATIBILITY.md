# سازگاری ۱۶ کیلوبایت — SedaLock

- **تاریخ:** ۲۰۲۶-۱۲-۰۴ (R1)
- **وضعیت: NOT_VERIFIED** — هیچ بررسی‌ای در اینجا ممکن نبود و هیچ ادعایی دربارهٔ سازگاری ۱۶ کیلوبایتی نمی‌شود کرد.

## ۱. چرا بررسی نشد (دلیلِ دقیق)

1. **هیچ فایل بومی‌ای روی دیسک نیست.** جست‌وجوی کل پروژهٔ اندروید برای `*.so` و `*.aar` صفر نتیجه داد — تنها فایلِ جار، `gradle-wrapper.jar` است. کتابخانه‌های بومی (sherpa-onnx، onnxruntime-android) در وابستگی‌های Gradle زندگی می‌کنند که هرگز دانلود نشده‌اند.
2. **Gradle هرگز اجرا نشده است.** `~/.gradle` وجود ندارد؛ هیچ `android/build` یا `app/build` نیست.
3. **شبکهٔ JVM در این محیط مسدود است** (`other_tcp = Deny`) — Gradle نمی‌تواند توزیعِ خود یا وابستگی‌های Maven را دانلود کند (رکورد: `~/workspace/ANDROID-SDK-INSTALL.md`).
4. `bundletool` در این محیط نصب نیست (`which bundletool` خالی است). `zipalign` هست (در `build-tools/36.0.0`) ولی بدون فایلِ `.so` چیزی برای بررسی ندارد.
5. در کدِ اندروید هیچ ارجاعی به ۱۶ کیلوبایت / `pageSize` نیست (جست‌وجو صفر نتیجه).

## ۲. چه چیزی باید بررسی شود (روی ماشینِ بیلد)

سازگاری ۱۶ کیلوبایتی یعنی همهٔ کتابخانه‌های بومیِ ELFs با مرزِ صفحهٔ ۱۶ کیلوبایتی هم‌راستا باشند (اندروید ۱۵+ روی دستگاه‌های ۱۶KB-page). فایل‌های مربوط:

- `libonnxruntime.so` (از sherpa-onnx و از onnxruntime-android — قاعدهٔ `pickFirst` در `app/build.gradle` مشخص می‌کند کدام نسخه در APK می‌ماند)
- `libsherpa-onnx-*.so` (از sherpa-onnx ‏v2.0.1)
- `libc++_shared.so` و هر `.so` دیگری از Capacitor / وابستگی‌ها

### دستورهای ماشینِ بیلد

```bash
# ۱. بیلدِ AAB
cd apps/client
./gradlew :app:bundleRelease

# ۲. بررسیِ هم‌راستاییِ ۱۶KB برای همهٔ .soهای هر ABI
#    (zipalign با ‎-P 16 صفحه‌های ۱۶KB را بررسی می‌کند؛ یا مستقیم از روی ELF)
cd app/build/outputs/bundle/release
unzip -o app-release.aab -d aab-unpacked
find aab-unpacked -name '*.so' | while read so; do
  echo "== $so"
  readelf -l "$so" | grep -E 'LOAD.*(R|RW)' | awk '{print $NF}'
done

# ۳. روشِ رسمی با bundletool (اگر نصب است):
bundletool build-apks --bundle=app-release.aab --output=app.apks
bundletool get-size total --apks=app.apks
# و بررسیِ دستیِ ELFها در APK استخراج‌شده با zipalign:
zipalign -c -P 16 -v 4 app.apk
```

**معیارِ «گذشت»:** همهٔ سگمنت‌های `LOAD` در همهٔ `.so`ها برای هر چهار ABI (`arm64-v8a`، `armeabi-v7a`، `x86_64`، `x86`) با ۱۶٬۳۸۴ بایت هم‌راستا باشند و `zipalign -c -P 16` بدون خطا بگذرد. اگر AGP ‏۸٫۱۳ و وابستگی‌ها قدیمی باشند، احتمالِ نیاز به ارتقای `onnxruntime-android` / `sherpa-onnx` یا افزودنِ `android:pageSize` / بازسازیِ `.so`ها هست — این تصمیم فقط پس از دیدنِ نتیجهٔ بررسی گرفته می‌شود، نه پیش از آن.

## ۳. نکتهٔ مرتبط: `pickFirst` برای `libonnxruntime.so`

`app/build.gradle` برای سه ABI قاعدهٔ `pickFirst 'lib/.../libonnxruntime.so'` دارد، چون sherpa-onnx و onnxruntime-android هر دو این فایل را می‌آورند. **کدام نسخه برنده می‌شود** — و آیا نسخهٔ برنده با ۱۶KB سازگار است — فقط در بیلد معلوم می‌شود. در اولین بیلد باید:

1. فایلِ برنده را از APK بیرون کشید و هشِ آن را با هر دو نسخهٔ مبدأ مقایسه کرد؛
2. هم‌راستاییِ ۱۶KB همان فایلِ برنده را بررسی کرد؛
3. در زمانِ اجرا ثابت کرد که هم نشستِ ONNX ‏(AASIST) و هم sherpa-onnx بار می‌شوند.

## ۴. وضعیتِ SDK در زمانِ نگارش

- `build-tools/36.0.0` (شامل `zipalign`، `aapt2`) و `platforms/android-36` نصب‌اند؛ JDK ‏Temurin ‏۱۷٫۰٫۲۱٫۱.
- Gradle ‏۸٫۱۴٫۳ و AGP ‏۸٫۱۳٫۰ اعلام شده‌اند ولی اجرا نشده‌اند.
