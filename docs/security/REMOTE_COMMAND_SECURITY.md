# امنیت فرمان از راه دور — SedaLock

- **تاریخ:** ۲۰۲۶-۱۲-۰۴ (R1)
- **مبنا:** کد واقعیِ خوانده‌شده (`app/services/fcm.py`، `app/api/remote_lock.py`، `SedaLockMessagingService.kt`، `CanonicalCrypto.kt`، `ServerApi.kt`).

## ۱. مسیر فرمان (دو مسیرِ ورود، یک مسیرِ خروج)

```
مسیر صوتی:  پورتال → POST /remote-lock/verify-and-lock (صدا + challenge_id)
              → دروازه‌ها → send_lock_command → FCM → گوشی → lockNow → lock-ack
مسیر پین:   پورتال → POST /remote-lock/emergency-pin (رمز + پین ۶ رقمی)
              → send_lock_command → FCM → گوشی → lockNow → lock-ack
```

هر دو مسیر پس از موفقیتِ سرور، `LOCK_DISPATCHED` برمی‌گردانند؛ **«قفل شد» فقط وقتی در پورتال نمایش داده می‌شود که رویدادِ `LOCK_ACKED` از سرور خوانده شود** (نظرسنجیِ رویدادها هر ۳ ثانیه، مهلت ۶۰ ثانیه). در R1 مسیر پین هم به همین نظرسنجی وصل شد — پیش از آن فقط «فرمان ارسال شد» نشان می‌داد و هیچ انتظاری برای ACK نبود.

## ۲. پیام FCM

- فقط-داده (data-only)؛ بدون بخش `notification`؛ اولویت بالای اندروید؛ TTL ‏۶۰ ثانیه.
- فیلدهای امضاشده (۷ فیلد، رشتهٔ کانونیِ `k=v` با `\n`): `action`، `device_id`، `command_id`، `issued_at_ms`، `expires_at_ms`، `nonce`، و امضا (`signature`، base64).
- امضا: Ed25519 با کلیدِ سرور؛ بررسیِ بومی با BouncyCastle ‏۱٫۸۷.

## ۳. ترتیبِ بررسی در گوشی (`SedaLockMessagingService`)

1. `action` باید `lock` باشد وگرنه `REJECTED_BAD_ACTION`.
2. `device_id` باید با دستگاهِ ذخیره‌شده برابر باشد وگرنه `REJECTED_DEVICE_MISMATCH`.
3. اعتمادِ سرور باید وجود داشته باشد وگرنه `REJECTED_NO_TRUST` — **هیچ فرمانی بدون کلیدِ عمومیِ سرورِ ذخیره‌شده اجرا نمی‌شود**.
4. امضای Ed25519 روی فیلدهای کانونی؛ هر خطا → `REJECTED_BAD_SIGNATURE` (fail-closed).
5. تازگی: اعتبار ۹۰٬۰۰۰ میلی‌ثانیه؛ صدورِ در آینده بیش از ۵ ثانیه → `REJECTED_NOT_YET_VALID`؛ گذشته از انقضا → `REJECTED_EXPIRED`.
6. nonce: اگر تکراری باشد → `REJECTED_NONCE_REPLAY`؛ nonce **پیش از قفل** دیده‌شده علامت می‌خورد (آخرین ۱۰۰ nonce نگه داشته می‌شود).
7. فقط بعد از همهٔ این‌ها: `LockEngine.lockNow` → overlay → ack در یک executor پس‌زمینه با **یک** تلاشِ دوباره پس از ۵ ثانیه؛ اگر ack نرسد `LOCK_ACK_FAILED` (هرگز برای همیشه تلاش نمی‌کند).

ردها چیزی به کاربر نشان نمی‌دهند؛ فقط audit می‌شوند.

## ۴. ack قفل

- `POST /devices/{device_id}/lock-ack` با امضای Ed25519 **دستگاه** (نه JWT) روی `{command_id, device_id, locked_at_epoch_ms, lock_method_used}`؛ سرور فقط وقتی `outcome == "LOCK_ACKED"` باشد موفقیت می‌شمارد.
- `LockAckDedupe` از ارسالِ دوبارهٔ ack برای یک `command_id` جلوگیری می‌کند (ذخیره در SharedPreferences).

## ۵. پین اضطراری

- `POST /remote-lock/emergency-pin`: رمز عبورِ حساب + پین ۶ رقمی؛ پس از موفقیت همان فرمانِ امضاشدهٔ FCM فرستاده می‌شود.
- پین در زمان ثبت‌نام گرفته می‌شود (`RegisterInput.emergency_pin`)؛ تغییر/بازنشانیِ پین در کد نیست — اگر کاربر پین را فراموش کند، هیچ مسیرِ بازیابی در API نیست (شکافِ محصول، نه امنیتیِ حاد).

## ۶. محدودیت نرخ و چالش

- چالش: TTL ‏۴۵ ثانیه در Redis (`challenge:{id}`)؛ یک‌بارمصرف.
- محدودیت نرخِ قفل: ۳ تلاشِ ناموفق در ۱۲۰ ثانیه → قفلِ ۳۰۰ ثانیه‌ای برای آن دستگاه.
- فرمانِ قفل: اعتبار ۹۰ ثانیه؛ پس از انقضا قابلِ استفاده نیست.

## ۷. شکاف‌ها و وضعیتِ زنده

| مورد | وضعیت |
|---|---|
| کلیدِ موقتِ سرور (اگر `SEDALOCK_SERVER_ED25519_PRIVATE_KEY_B64` تنظیم نشود، هر ری‌استارت اعتمادِ قبلی را باطل می‌کند) | **باز** — `security.py:67-83` |
| هیچ ارسالِ FCMای تا امروز ثبت نشده (نه message-id، نه توکنِ دستگاه) | **NOT_VERIFIED** |
| `init_firebase()` فقط از `send_lock_command()` صدا زده می‌شود | کد موجود؛ اجرای زنده ندارد |
| هیچ مسیرِ بازیابی/تغییرِ پین اضطراری | **باز** (محصول) |
| nonce فقط ۱۰۰ تای آخر؛ راه‌اندازیِ دوبارهٔ برنامه nonceها را نگه می‌دارد؟ (EncryptedSharedPreferences — بله، ماندگار است) | کد موجود؛ رفتارِ زنده تأییدنشده |
