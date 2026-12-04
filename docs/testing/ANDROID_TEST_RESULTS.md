# نتایج تست اندروید — SedaLock

- **تاریخ نگارش:** ۲۰۲۶-۱۲-۰۴ (R1، Worker F)
- **وضعیت: NOT_VERIFIED — هرگز اجرا نشده** — نه در فاز ۳ و نه در R1. این کارگر تستِ اندروید را اجرا نکرده است (بدون JVM/Gradle در زمانِ نگارش؛ SDK نصب شده ولی شبکهٔ JVM مسدود است — رکورد: `~/workspace/ANDROID-SDK-INSTALL.md`).

## موجودیِ تست‌ها (شمارشِ فایل، نه اجرا)

- **۹ فایل** در `apps/client/android/app/src/test/java/ir/sedalock/app/` (۸ فایل `.kt` + ‏۱ فایل `ExampleUnitTest.java`).
- **۹۱ حاشیهٔ `@Test`** در مجموع:

| فایل | `@Test` |
|---|---|
| `fcm/CanonicalCryptoTest.kt` | ۱۰ |
| `fcm/CommandFreshnessTest.kt` | ۱۱ |
| `lock/AuditLogStoreTest.kt` | ۷ |
| `lock/LockAckDedupeTest.kt` | ۶ |
| `lock/LockEngineTest.kt` | ۱۱ |
| `ml/AudioUtilsTest.kt` | ۱۳ |
| `ml/PersianAsrTest.kt` | ۱۷ |
| `ml/VerifyPipelineTest.kt` | ۱۵ |
| `ExampleUnitTest.java` | ۱ |

نکتهٔ طراحی: `CanonicalCryptoTest` برای API ‏۲۴/۲۵ از `java.util.Base64` استفاده می‌کند و در نبودِ آن به `android.util.Base64` می‌افتد، تا تست روی JVM اجرا شود و `minSdk` همان ۲۴ بماند (گزارش فاز ۳).

## دستورِ اجرای تازه (برای ماشینِ بیلد، وقتی Gradle راه افتاد)

```bash
cd apps/client/android
./gradlew :app:testDebugUnitTest
```

گزارشِ HTML در `app/build/reports/tests/testDebugUnitTest/` ساخته می‌شود. نتیجهٔ آن اجرا باید همین سند را جایگزین کند (تعدادِ دقیقِ پاس/ناموفق + نامِ تست‌های ناموفق، اگر هست).

## چه چیزی با تستِ واحد پوشش داده نمی‌شود

- دانلودِ مدل‌ها (`ModelManager.ensureModelsLoaded`) و بار شدنِ نشست‌های ONNX — نیاز به دستگاه/شبیه‌ساز دارد.
- `GuardService` و `LockEngine.lockNow` روی دستگاهِ واقعی (dpm / دسترس‌پذیری).
- دریافتِ FCM و کل زنجیرهٔ امضا → قفل → ack.
- همهٔ این‌ها در `docs/testing/REAL_DEVICE_TEST_PLAN.md` هستند.
