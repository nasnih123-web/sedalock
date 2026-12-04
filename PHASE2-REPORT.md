# گزارش فاز ۲ — سپر صوتی (SedaLock): فرانت‌اند React + Glisse

تاریخ: ۱۳ آذر ۱۴۰۵ (۳ دسامبر ۲۰۲۶)

وضعیت کلی: فاز ۲ ساخته شد — هر ۶ نما، پل بومی تایپ‌اسکریپت، استورها، کلاینت API و
پس‌زمینهٔ زنده کامل‌اند؛ `typecheck` و `build` بدون خطا، تست‌های Vitest ‏۱۰ از ۱۰ پاس.

فازهای ۳ و ۴ شروع نشده‌اند؛ هیچ کامیتی و پوشی انجام نشده است.

## مهارت گلیس — خوانده شد و اختلاف ندارد

پیش از ساخت، کل مهارت خوانده شد (`SKILL.md` ،`components.md` ،`theming.md` و هر چهار
فایل قوانین). هیچ اختلاف مادی بین مهارت و متن مأموریت نیست. دو نکتهٔ هم‌راستایی:

- مهارت می‌گوید ایمپورت CSS گلیس لازم نیست، ولی مأموریت `import "glisse/styles.css"`
  را در `main.tsx` می‌خواهد — طبق مأموریت عمل شد (با راهنمای first-paint خود مهارت هم سازگار است).
- مهارت می‌گوید برای کامپوننت‌های گلیس media query کاهش حرکت اضافه نکنید — بریف برای
  `AuroraBackdrop` که انیمیشن CSS خودمان است (نه کامپوننت گلیس) media query می‌خواهد؛
  همان‌طور محدود به پس‌زمینه اعمال شد و رفتار حرکتی خود گلیس دست نخورده ماند.

## فایل‌های ساخته‌شده

ریشه:

```
~/workspace/sedalock/apps/client
```

### پیکربندی و زیرساخت

```
package.json
package-lock.json
vite.config.ts
vitest.config.ts
tsconfig.json
tsconfig.node.json
index.html
capacitor.config.ts
android/
```

### تم

```
src/index.css
src/theme/glisse-tokens.css
src/theme/typography.css
src/theme/rtl.css
```

### پوسته و پس‌زمینه

```
src/main.tsx
src/App.tsx
src/components/AppTabBar.tsx
src/components/backdrop/AuroraBackdrop.tsx
src/components/backdrop/AuroraBackdrop.css
```

### پل بومی، استورها و API

```
src/bridge/voiceLockPlugin.ts
src/store/useAppStore.ts
src/store/useAuthStore.ts
src/store/useGuardStore.ts
src/api/client.ts
```

### نماها و ابزار

```
src/screens/OnboardingWizard.tsx
src/screens/VoiceEnrollment.tsx
src/screens/GuardDashboard.tsx
src/screens/RemoteLockPortal.tsx
src/screens/SecuritySettings.tsx
src/screens/AuditLogSheet.tsx
src/screens/SafeTestModal.tsx
src/lib/wav.ts
```

### تست‌ها

```
src/test/setup.ts
src/test/no-onchange.test.ts
src/test/backdrop.test.tsx
src/test/aria-labels.test.tsx
```

## نسخه‌های نصب‌شده (همه هم‌خانوادهٔ نسخه‌های قفل‌شده؛ هیچ جایگزینی ماژور)

```
glisse 1.0.2
vite 8.4.1 (قفل‌شده ^8.3.7)
react / react-dom 19.3.1 (قفل‌شده ^19.3.0)
typescript 5.9.3 (قفل‌شده ^5.8.0)
@capacitor/core 8.6.3 / cli 8.6.3 / android 8.6.3 (قفل‌شده ^8.5.0)
@capacitor/haptics 8.0.2
@capacitor/keyboard 8.0.6 (قفل‌شده ^8.0.4)
zustand 5.1.0
tailwindcss 4.3.5
@vitejs/plugin-react 6.3.1
@fontsource-variable/vazirmatn 5.3.0
lucide-react 1.87.0
vitest 5.1.2
jsdom 31.0.1
@testing-library/react 16.3.3
@testing-library/jest-dom 8.0.0
```

## چه چیزی ساخته شد — به‌ازای هر تحویل

- **اسکلت:** پیکربندی Vite 8 + Tailwind 4 (فقط چیدمان و فاصله‌گذاری)، `tsconfig`
  با `strict: true`، `index.html` با `lang="fa" dir="rtl" data-theme="dark"` و
  `viewport-fit=cover`، و `dist` ساخته‌شده.
- **تم:** توکن‌های `--lg-*` دقیقاً طبق مأموریت (تیره + روشن)، وزیرمتن با ارقام فارسی
  (`ss01`)، راست‌به‌چپ، کلاس `.sedalock-lens-orb` برای لنز دایره‌ای.
- **پس‌زمینهٔ زنده:** `AuroraBackdrop` با صفت اجباری `data-glisse-backdrop=""`، چهار
  گرادیان شعاعی (سرمه‌ای نیمه‌شب، کبالت، فیروزه‌ای، آمتیست)، حرکت ۲۴ ثانیه‌ای، تشدید
  هالهٔ مرکزی هنگام تشخیص گفتار، و `prefers-reduced-motion` برای انیمیشن خودمان.
- **پل بومی:** قرارداد تایپ‌اسکریپت دقیقاً طبق مأموریت §۴٫۲ (هر ۱۴ متد + هر ۲ رویداد
  شنونده) با فالبک واقعی وب: ضبط واقعی با `MediaRecorder` و RMS واقعی، رد
  `finalizeVoiceprint` در وب با پیام فارسی (هرگز بردار جعلی برنمی‌گردد)، قفل در وب
  `{locked: false, methodUsed: 'unavailable-web'}`.
- **استورها:** زوستند ۵ — `useAppStore` (تم، شیشهٔ کم‌مصرف، تب، آنبوردینگ، شیت ثبت صدا؛
  ماندگار)، `useAuthStore` (توکن‌ها، دستگاه، آدرس API؛ ماندگار)، `useGuardStore`
  (وضعیت نگهبان؛ ماندگار نیست).
- **کلاینت API:** تایپ‌شده دقیقاً مطابق بک‌اند فاز ۱ (خوانده‌شده از سورس بک‌اند، نه حدس):
  ثبت‌نام/ورود/تازه‌سازی، ثبت دستگاه و تنظیمات، همگام‌سازی اثر صدا، ثبت صوتی، چالش،
  تأیید و قفل، پین اضطراری، تاریخچه؛ Bearer + یک بار تلاش تازه‌سازی پس از ۴۰۱؛ خطا
  با پوشهٔ `{error_code, message_fa, details?}`.
- **ویزارد راه‌اندازی:** ۴ گام با `Progress value={step} max={4}`؛ ورود/ثبت‌نام،
  مجوزهای میکروفون و اعلان، فعال‌سازی مدیر دستگاه با متن افشای دقیق مأموریت، راهنمای
  باتری سامسونگ/شیائومی/پیکسل.
- **ثبت اثر صدا:** شیت «ثبت اثر صدای مالک» با `snapPoints={[0.88]}`، عبارت پیش‌فرض
  «گوشی قفل شو»، پیشرفت ۵ نمونه، نمودار موج زندهٔ SVG از `onAudioLevel`، همگام‌سازی
  با سرور پس از نمونهٔ ۵.
- **داشبورد نگهبان:** توربار با عنوان و منوی سریع، لنز شیشه‌ای ۱۸۴×۱۸۴ با تغییر رنگ
  بر اساس گوش دادن، دو کارت وضعیت (روش قفل، اتصال از راه دور)، دکمه‌های تست ایمن و
  گزارش رویدادها، تب‌بار شناور ۴ تبه.
- **پورتال قفل از راه دور:** انتخاب دستگاه، چالش یک‌بارمصرف با تایمر ۴۵ ثانیه‌ای، ضبط
  با Web Audio و تبدیل به WAV ۱۶ کیلوهرتز، نمایش ۴ دروازه تا `LOCK_ACKED` (با نظرسنجی
  رویدادها)، مسیر پین اضطراری. در مرورگر وب مستقل هم کار می‌کند.
- **تنظیمات امنیتی:** اسلایدر ۵۰–۸۵ با راهنمای ۵۵/۶۵/۷۵ و ذخیرهٔ debounce، انتخاب روش
  قفل با دیالوگ غیرقابل رد برای دسترس‌پذیری، انتخاب پوسته، سوییچ حالت بهینهٔ گرافیکی،
  حذف اثر صدا با تأییدیه.
- **تاریخچه و تست ایمن:** شیت تاریخچه با `snapPoints={[0.55, 0.9]}` و ادغام رویدادهای
  سرور و محلی؛ مودال تست ایمن با حالت خشک و قفل واقعی با شمارش معکوس ۳ ثانیه‌ای قابل لغو.
- **کپسیتر:** `capacitor.config.ts` با `ir.sedalock.app` و `webDir: 'dist'`؛
  `npx cap add android` موفق بود و پوشهٔ `android/` ساخته شد. پلاگین `SystemBars`
  در `@capacitor/core` ۸٫۶٫۳ وجود دارد و وصل شد (استایل تیره/روشن بر اساس تم، فقط
  روی نیتیو)؛ هیچ `resizeOnFullScreen` و هیچ `adjustPan` در هیچ‌جا نیست.

## انحراف‌های ثبت‌شده (با دلیل)

- **فرم پین اضطراری با `Modal` ساخته شد، نه `Dialog`.** مستندات گلیس برای `Dialog`
  هیچ `children` ندارد و قانون ترکیب‌بندی مهارت می‌گوید «فرم → `Modal`». طبق دستور
  «مهارت بر بریف مقدم است» همین کار شد. دیالوگ‌های تأیید (دسترس‌پذیری و حذف اثر صدا)
  همچنان `Dialog` مانده‌اند.
- **تب‌بار در کامپوننت مشترک `AppTabBar` است** که هر نما (داشبورد، پورتال، تنظیمات)
  آن را رندر می‌کند؛ نتیجهٔ بصری همان تب‌بار شناور ۴ تبهٔ مشخصات است، بدون ریمونت
  شدن هنگام جابه‌جایی تب‌ها.
- **`package.json` دارای `"type": "module"` شد** (در بریف نبود) — هشدار لودر ESM ویت
  را حذف می‌کند؛ بیلد پس از آن دوباره تأیید شد.

## دو خطای تایپ‌چک در یکپارچه‌سازی — پیدا و اصلاح شد

پس از رسیدن هر سه بخش، `npx tsc --noEmit` دو خطا داد (هر دو در نماها، هر دو از یک ریشه:
قرارداد `addListener` یک `Promise<{remove}>` برمی‌گرداند، نه تابع حذف مستقیم):

1. `GuardDashboard.tsx` — وعدهٔ شنونده را در آرایهٔ توابع حذف می‌گذاشت؛ اصلاح شد به
   ذخیرهٔ `() => { void handle.remove(); }` پس از resolve.
2. `VoiceEnrollment.tsx` — وعده را به‌عنوان cleanup در `useEffect` برمی‌گرداند؛
   اصلاح شد به ذخیرهٔ `remove` و برگرداندن تابع پاکسازی.

پس از اصلاح، تایپ‌چک صفر خطا.

## نتیجهٔ راستی‌آزمایی — دقیق

```
npm run typecheck
tsc --noEmit — صفر خطا (exit 0)

npm run build
✓ built in ~1s — 2230 ماژول، dist صادر شد (JS ‏484 kB، gzip ‏146 kB)

npm test
Test Files  3 passed (3)
Tests  10 passed (10)
```

- **(الف) نبود `onChange`:** تست استاتیک همهٔ فایل‌های `src` را می‌خواند و نبود
  `onChange` خالی را اثبات می‌کند؛ همچنین اثبات می‌کند `onValueChange` و
  `onCheckedChange` و `onOpenChange` واقعاً استفاده شده‌اند (تست تهی نیست).
- **(ب) `data-glisse-backdrop`:** رندر مستقیم `AuroraBackdrop` (در هر دو حالت گفتار)
  و رندر کامل `App` — صفت در DOM هست.
- **(ج) `aria-label` فارسی:** رندر زندهٔ هر چهار نمای اصلی و اسکن استاتیک سه نمای
  دیالوگی؛ هر کنترل بدون متنِ ما برچسب فارسی دارد. برچسب‌های ثابت انگلیسیِ خود گلیس
  («Clear» ،«Close» ،«Resize» ،«Show options» ،«Toggle Sidebar» ،«Loading») که API
  عمومی اجازهٔ تغییرشان را نمی‌دهد، در تست صریحاً مستثنا و مستند شده‌اند.
- **سرور توسعه:** `npm run dev` روی پورت ۵۱۹۹ — HTTP 200 با پوستهٔ صحیح
  (`lang="fa" dir="rtl" data-theme="dark"`)؛ پس از تست متوقف شد.

برای اجرای تست‌ها در jsdom سه ماک محیطی لازم بود (`matchMedia` ،`ResizeObserver` ،
`IntersectionObserver`) چون jsdom آن‌ها را ندارد؛ در مرورگر واقعی وجود دارند. خروجی
تست دو هشدار بی‌ضرر هم دارد: `getContext()` کانوس در jsdom پیاده نشده (گلیس برای خم
شیشه از کانوس استفاده می‌کند) و یک هشدار `act(...)` از به‌روزرسانی ناهمگام وضعیت
داشبورد — هیچ‌کدام خطا نیستند و رفتار برنامه را تغییر نمی‌دهند.

## چیزی که در این محیط راستی‌آزمایی نشد و چرا

- **اجرا روی دستگاه اندرویدی واقعی / تعامل زنده در مرورگر:** هیچ Android SDK اینجا نیست؛
  `npx cap sync android` و بیلد Gradle مال فاز ۳ است. رفتار زمان اجرا (ضبط واقعی،
  شمارش معکوس، نظرسنجی `LOCK_ACKED`) فقط از روی کد بررسی شده است.
- **تماس زنده با بک‌اند:** بک‌اند در این فاز بالا نبود؛ کلاینت API دقیقاً از روی سورس
  بک‌اند فاز ۱ تایپ شد، ولی هیچ فراخوانی end-to-end انجام نشد.
- **نماهای دیالوگی در jsdom:** `Sheet` و `Modal` روی `<dialog>` بومی سوارند و jsdom
  باز شدن آن را مثل مرورگر ندارد؛ برچسب‌های آن‌ها استاتیک بررسی شدند، نه با رندر زنده.

## دستورات اجرا

### تایپ‌چک و بیلد و تست

```
cd ~/workspace/sedalock/apps/client
npm run typecheck
npm run build
npm test
```

### سرور توسعه

```
cd ~/workspace/sedalock/apps/client
npm run dev
```

### ساخت اندروید — فاز ۳ (اینجا انجام نشده است)

```
cd ~/workspace/sedalock/apps/client
npx cap sync android
```

## کارهای باز

- فاز ۳: کوتین بومی، `cap sync android` و بیلد Gradle.
- مدارک فایربیس هنوز از مالک نرسیده است (برای FCM واقعی).
- ۲ تست خط لولهٔ کامل فاز ۱ هنوز به ضبط واقعی صدا نیاز دارند (جدا از فاز ۲).
