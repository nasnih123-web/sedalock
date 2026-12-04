# ممیزی وابستگی‌ها — SedaLock (R1)

- **تاریخ:** ۲۰۲۶-۱۲-۰۴ (۱۳ آذر ۱۴۰۵)، ساعت ~۰۲:۵۵ تهران
- **ممیزی‌کننده:** Worker F (R1)
- **روش:** ایستا و خواندنی؛ هیچ نصبی، هیچ به‌روزرسانی‌ای و هیچ Gradleای اجرا نشد. نسخه‌های فرانت‌اند و بک‌اند از روی فایل قفل و محیط مجازیِ واقعی خوانده شده‌اند؛ نسخه‌های اندروید فقط «اعلام‌شده» در `build.gradle` هستند و هرگز resolve نشده‌اند.
- **وضعیت کلی:** فرانت‌اند و بک‌اند **تأییدشده** (resolved)؛ اندروید **اعلام‌شده‌فقط** (declared-only) — چند بررسی وابسته به resolve، **مسدود (BLOCKED)** است.

## ۱. فرانت‌اند — نسخه‌های واقعیِ resolveشده (از `apps/client/package-lock.json`)

`package-lock.json` از نوع lockfileVersion 3 است و دقیقاً همان نسخه‌هایی را resolve می‌کند که `package.json` خواسته است. هیچ جایگزینی ماژور یا نسخهٔ شناورِ حل‌نشده نیست.

| بسته | اعلام‌شده در `package.json` | resolveشده در `package-lock.json` |
|---|---|---|
| `react` | `^19.3.1` | **19.3.1** |
| `react-dom` | `^19.3.1` | **19.3.1** |
| `typescript` | `^5.9.3` | **5.9.3** |
| `vite` | `^8.4.1` | **8.4.1** |
| `glisse` | `^1.0.2` | **1.0.2** |
| `tailwindcss` | `^4.3.5` | **4.3.5** |
| `@tailwindcss/vite` | `^4.3.5` | **4.3.5** |
| `@capacitor/core` | `^8.6.3` | **8.6.3** |
| `@capacitor/android` | `^8.6.3` | **8.6.3** |
| `@capacitor/cli` | `^8.6.3` | **8.6.3** |
| `@capacitor/haptics` | `^8.0.2` | **8.0.2** |
| `@capacitor/keyboard` | `^8.0.6` | **8.0.6** |
| `zustand` | `^5.1.0` | **5.1.0** |
| `@fontsource-variable/vazirmatn` | `^5.3.0` | **5.3.0** |
| `lucide-react` | `^1.87.0` | **1.87.0** |
| `@vitejs/plugin-react` | `^6.3.1` | **6.3.1** |
| `vitest` (dev) | `^5.1.2` | **5.1.2** |
| `jsdom` (dev) | `^31.0.1` | **31.0.1** |
| `@testing-library/react` (dev) | `^16.3.3` | **16.3.3** |
| `@testing-library/jest-dom` (dev) | `^8.0.0` | **8.0.0** |
| `@types/react` (dev) | `^19.3.3` | **19.3.3** |
| `@types/react-dom` (dev) | `^19.3.0` | **19.3.0** |

نکته‌ها:

- بستهٔ Glisse با نام **`glisse`** نصب است، نه `@glisse/react` — در lockfile هیچ ورودی‌ای با آن نام نیست.
- `node_modules/` موجود است (۲۳۵ مگابایت) و `dist/` ساخته‌شده وجود دارد؛ `npm run typecheck` صفر خطا و `npm run build` موفق است (بیلد ۲٫۸۲ ثانیه، JS ‏۴۸۶٫۸۹ kB ‏/ gzip ‏۱۴۶٫۳۹ kB).
- `package.json` هیچ تغییری در R1 نکرده است — هیچ وابستگی‌ای «اشتباه» تشخیص داده نشد، پس دست نخورده ماند.
- `@types/react` ‏۱۹٫۳٫۳ و `@types/react-dom` ‏۱۹٫۳٫۰ با React ‏۱۹٫۳٫۱ هم‌خوان‌اند.
- `glisse` ‏۱٫۰٫۲: نسخهٔ قفل‌شده‌ای که همهٔ راه‌حل‌های RTL (معکوس کردن آیتم‌ها + `direction: ltr`) و متغیر داخلی `--lg-tab-width` روی آن پین شده‌اند؛ در صورت ارتقای Glisse باید هندسهٔ کنترل‌های قطعه‌ای دوباره بررسی شود (FIX-REPORT).

## ۲. بک‌اند — نسخه‌های واقعیِ نصب‌شده (از `apps/backend/.venv`)

پایتونِ venv: **3.12.3**. همهٔ نسخه‌های زیر با `pip list` / `importlib.metadata` از همان venv خوانده شده‌اند، نه از روی `pyproject.toml`.

| بسته | اعلام‌شده در `pyproject.toml` | نصب‌شده در `.venv` |
|---|---|---|
| `fastapi` | `>=0.165.0` | **0.165.1** |
| `uvicorn` | `>=0.30.0` | **0.55.0** |
| `pydantic` | `>=2.14.4` | **2.14.4** |
| `pydantic-settings` | `>=2.5.0` | **2.16.4** |
| `sqlalchemy` | `>=2.1.6` | **2.1.9** |
| `asyncpg` | `>=0.32.0` | **0.32.0** |
| `aiosqlite` | `>=0.20.0` | **0.22.1** |
| `alembic` | `>=1.13.0` | **1.20.1** |
| `pgvector` | `>=0.4.0` | **0.5.1** |
| `redis` | `>=5.0.0` | **8.2.0** |
| `firebase-admin` | `>=7.0.0` | **7.8.0** |
| `cryptography` | `>=42.0.0` | **51.0.0** |
| `argon2-cffi` | `>=23.1.0` | **25.1.0** |
| `pyjwt` | `>=2.8.0` | **2.15.1** |
| `python-multipart` | `>=0.0.9` | **0.0.34** |
| `numpy` | `>=1.26.0` | **2.5.5** |
| `scipy` | `>=1.11.0` | **1.18.1** |
| `soundfile` | `>=0.12.0` | **0.14.0** |
| `onnxruntime` | `>=1.17.0` | **1.32.0** |
| `sherpa-onnx` | `>=2.0.3` | **2.0.3** |
| `faster-whisper` | `>=1.0.0` | **1.2.1** |
| `httpx` | `>=0.27.0` | **0.28.1** |
| `pytest` (dev) | `>=8.0.0` | **9.2.0** |
| `pytest-asyncio` (dev) | `>=0.23.0` | **1.5.0** |
| `anyio` (dev) | `>=4.0.0` | **4.16.0** |

نکته‌ها:

- `requires-python >=3.12,<3.14` است و venv روی 3.12.3 است — در بازه است.
- **Vosk نصب نیست:** در `.venv` هیچ بستهٔ `vosk` نیست (`import vosk` خطای `ModuleNotFoundError` می‌دهد) و در کد بک‌اند هیچ `import vosk` نیست؛ فایل‌های مدل Vosk (زیپ ۵۳ مگابایت + پوشهٔ استخراج‌شدهٔ ۹۷ مگابایت) وزنِ مرده‌اند. مسیر ASR بک‌اند فقط faster-whisper است.
- `sherpa-onnx` ‏۲٫۰٫۳ با `onnxruntime` ‏۱٫۳۲٫۰ هم‌نسخهٔ نسخهٔ اندرویدیِ `onnxruntime-android` ‏۱٫۳۲٫۰ است (به‌صورت جداگانه اعلام شده، نه وابسته).
- `requirements*.txt` وجود ندارد — وابستگی‌ها فقط در `pyproject.toml` زندگی می‌کنند.

## ۳. اندروید — فقط اعلام‌شده، هرگز resolve نشده (BLOCKED)

همهٔ نسخه‌های زیر از `apps/client/android/build.gradle`، `apps/client/android/app/build.gradle`، `variables.gradle` و `gradle-wrapper.properties` خوانده شده‌اند. **هیچ‌کدام resolve نشده است:** در این محیط `~/.gradle` وجود ندارد، هیچ `android/build` یا `app/build` نیست، و Gradle هرگز اجرا نشده است (اجرای Gradle در حال حاضر به‌علت مسدود بودن شبکهٔ JVM در runtime — `other_tcp = Deny` — ممکن نیست؛ رکورد کامل در `~/workspace/ANDROID-SDK-INSTALL.md`).

| مؤلفه | اعلام‌شده |
|---|---|
| Gradle (wrapper) | **8.14.3** (`gradle-8.14.3-all.zip`) |
| Android Gradle Plugin | **8.13.0** (`com.android.tools.build:gradle:8.13.0`) |
| Kotlin Gradle Plugin / stdlib | **2.4.21** |
| `google-services` plugin | **4.4.4** |
| `minSdkVersion` / `compileSdkVersion` / `targetSdkVersion` | **24 / 36 / 36** |
| `jvmTarget` | **17** (JDK نصب‌شده: Temurin 17.0.21.1) |
| Firebase BoM | **35.2.0** (`platform('com.google.firebase:firebase-bom:35.2.0')`) |
| `firebase-messaging` | **بدون نسخه** — BoM مدیریت می‌کند؛ ماژول اصلی استفاده می‌شود، نه KTX قدیمی (`firebase-messaging-ktx` منسوخ است و در build.gradle به‌صراحت منع شده) |
| `sherpa-onnx` (JitPack) | **v2.0.1** (`com.github.k2-fsa:sherpa-onnx:v2.0.1`) |
| `onnxruntime-android` | **1.32.0** |
| `androidx.security:security-crypto` | **1.1.0** |
| `bcprov-jdk18on` | **1.87** |
| `junit` / `espresso-core` / `androidx.test.ext:junit` | **4.13.2 / 3.7.0 / 1.3.0** |
| `cordovaAndroid` | **14.0.1** |
| `androidx.appcompat` / `core` / `activity` / `fragment` / `webkit` / `coordinatorlayout` / `core-splashscreen` | **1.7.1 / 1.17.0 / 1.11.0 / 1.8.9 / 1.14.0 / 1.3.0 / 1.2.0** |

### بررسی‌های وابسته به resolve — مسدود

- **نسخهٔ resolveشدهٔ `firebase-messaging` از BoM ‏۳۵٫۲٫۰:** بدون اجرای Gradle دانسته نمی‌شود. حدس زده نمی‌شود. دستور روی ماشین بیلد: `./gradlew :app:dependencies --configuration releaseRuntimeClasspath | grep firebase-messaging`.
- **JNA (وابستگیِ انتقالیِ sherpa-onnx):** در کد بومی هیچ ارجاع مستقیمی به JNA نیست؛ اینکه sherpa-onnx ‏v2.0.1 چه نسخهٔ JNA (یا `sherpa-onnx-core`) را می‌آورد، فقط از درخت وابستگیِ resolveشده معلوم می‌شود. دستور: `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` و جست‌وجوی `jna` / `sherpa-onnx`.
- **`libonnxruntime.so` تکراری:** `app/build.gradle` برای سه ABI (`arm64-v8a`، `armeabi-v7a`، `x86_64`) قاعدهٔ `pickFirst` دارد، چون sherpa-onnx و onnxruntime-android هر دو این `.so` را بسته‌بندی می‌کنند. اینکه کدام نسخه برنده می‌شود و آیا نشست ONNX ‏(AASIST) و sherpa-onnx هر دو در زمان اجرا بار می‌شوند، فقط با اولین بیلد Gradle و اجرای روی دستگاه معلوم می‌شود — **نه با حدس**.
- **سازگاری ۱۶ کیلوبایت:** هیچ فایل `.so` یا `.aar` در پروژهٔ اندروید روی دیسک نیست (جست‌وجو صفر نتیجه داد)، پس هیچ بررسی‌ای در اینجا ممکن نبود؛ رکورد کامل در `docs/android/16KB_COMPATIBILITY.md` — وضعیت **NOT_VERIFIED**.

### وضعیت SDK در زمان ممیزی (بررسی‌شده، نه نقل‌قول)

- `ANDROID_HOME = ~/workspace/android-sdk` — `platforms/android-36` (rev 2)، `build-tools/36.0.0` (شامل `zipalign` و `aapt2`)، `platform-tools/37.0.3` نصب‌اند.
- `bundletool` در این محیط نیست (`which bundletool` خالی).
- `~/.gradle` وجود ندارد.

## ۴. نتیجه

- فرانت‌اند و بک‌اند: نسخه‌ها واقعی و هم‌خوان‌اند؛ هیچ وابستگی‌ای نیاز به تغییر نداشت — `package.json` و `package-lock.json` در R1 دست نخورده‌اند.
- اندروید: همهٔ نسخه‌ها اعلام‌شده‌فقط‌اند؛ سه بررسیِ resolveمحور (نسخهٔ `firebase-messaging`، JNA، برندهٔ `libonnxruntime.so`) تا اولین اجرای Gradle روی ماشین بیلد **BLOCKED** می‌مانند.
- Vosk: وزن مردهٔ بک‌اند (مدل روی دیسک، بسته نصب نیست، کد استفاده نمی‌کند) — حذف یا نگه‌داشت آن تصمیم مالک است، نه ممیزی وابستگی.
