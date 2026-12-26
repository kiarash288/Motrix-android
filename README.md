# Motrix برای اندروید

نسخهٔ اندرویدی و غیررسمی [Motrix](https://github.com/agalwood/Motrix) برای استفادهٔ شخصی. این برنامه همان هسته و رابط کاربری رسمی Motrix 2.7.2 را روی گوشی اجرا می‌کند. برنامهٔ کار و وضعیت امکانات در [ROADMAP.md](ROADMAP.md) است.

**نیاز دارد به:** اندروید ۸ یا جدیدتر، پردازندهٔ ۶۴ بیتی ARM ‏(arm64، تقریباً همهٔ گوشی‌های امروزی)، و Android System WebView به‌روز.

## ساخت APK

پیش‌نیاز: Node.js 22 یا 24 همراه corepack، ‏JDK 17+، ‏Android SDK 35، ‏git، ‏Rust با rustup، ‏Python 3 با `pip install ziglang==0.13.0`، و `llvm-strip`.

```bash
rustup target add aarch64-unknown-linux-musl
node runtime/build.mjs          # کد Motrix را دریافت می‌کند، وصله می‌زند و می‌سازد
./gradlew assembleRelease       # app/build/outputs/apk/release/
```

برای امضا با کلید خودتان، `MOTRIX_KEYSTORE` (مسیر فایل، با کلیدی به نام `motrix`) و `MOTRIX_KEYSTORE_PASSWORD` را تنظیم کنید. به‌روزرسانی روی گوشی فقط با همان کلید ممکن است.

## ساختار

| مسیر | کار |
| --- | --- |
| `runtime/build.mjs`، `runtime.lock.json` | دریافت کد و فایل‌های رسمی با نسخه و اثرانگشت ثابت، ساخت و بسته‌بندی آن‌ها |
| `runtime/patches/`، `runtime/src/android-features.ts` | روشن کردن امکاناتی که Motrix فقط در نسخهٔ دسکتاپ دارد |
| `runtime/src/texts.json` | متن‌های مخصوص گوشی و ترجمه‌های فارسی که در نسخهٔ اصلی نبود |
| بقیهٔ `runtime/src/` | سازگار کردن Node.js و aria2 با اندروید، و اتصال صفحه به گوشی |
| `runtime/test/` | آزمایش هسته روی لینوکس با همان فیلتر فراخوان‌های سیستمی که اندروید روی برنامه‌ها می‌گذارد |
| `app/` | برنامهٔ اندروید (Kotlin، بدون کتابخانهٔ جانبی) |
| `app/test/` | آزمایش برنامه روی شبیه‌ساز اندروید |
| `.github/workflows/android.yml` | ساخت و آزمایش خودکار در GitHub با هر Pull Request |

## مجوزها

کد این مخزن تحت MIT است. Motrix هم MIT است، اما APK شامل بخش‌هایی با مجوز دیگر است:

- نسخهٔ اختصاصی [aria2](https://github.com/motrixapp/aria2) تحت GPL-2.0-or-later. اگر APK را به کسی می‌دهید باید کد منبع آن را هم در دسترس بگذارید. اینجا دو جای آن در کد ماشین تغییر کرده است: شمارهٔ یک فراخوان سیستمی، و بررسی نشانی‌های شبکه هنگام شروع (`ANDROID_FIXES` در `runtime/build.mjs`).
- چند آیکن رابط کاربری MIT نیستند. فهرست آن‌ها در `THIRD_PARTY_NOTICES.md` نسخهٔ اصلی است.

این پروژه وابسته به سازندگان Motrix نیست.
