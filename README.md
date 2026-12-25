# Motrix برای اندروید

نسخهٔ اندرویدی و غیررسمی [Motrix](https://github.com/agalwood/Motrix) برای استفادهٔ شخصی. این برنامه همان هسته و رابط کاربری رسمی Motrix 2.7.2 را روی گوشی اجرا می‌کند. برنامهٔ کار و وضعیت امکانات در [ROADMAP.md](ROADMAP.md) است.

**نیاز دارد به:** اندروید ۸ یا جدیدتر، پردازندهٔ ۶۴ بیتی، و Android System WebView به‌روز.

## ساخت APK

پیش‌نیاز: Node.js 22+، JDK 17+، ‏Android SDK 35، ‏git، ‏Rust با rustup، ‏Python 3 با `pip install ziglang==0.13.0`، و `llvm-strip`.

```bash
rustup target add aarch64-unknown-linux-musl
node runtime/build.mjs          # هستهٔ Motrix را دریافت و آماده می‌کند
./gradlew assembleRelease       # app/build/outputs/apk/release/
```

برای امضا با کلید خودتان، `MOTRIX_KEYSTORE` (مسیر فایل، با کلیدی به نام `motrix`) و `MOTRIX_KEYSTORE_PASSWORD` را تنظیم کنید. به‌روزرسانی روی گوشی فقط با همان کلید ممکن است.

## ساختار

| مسیر | کار |
| --- | --- |
| `runtime/build.mjs`، `runtime.lock.json` | دریافت فایل‌های رسمی با اثرانگشت ثابت و بسته‌بندی آن‌ها |
| `runtime/src/` | سازگار کردن Node.js و aria2 با اندروید، و اتصال صفحه به گوشی |
| `runtime/test/` | آزمایش هسته روی لینوکس با شبیه‌سازی محدودیت‌های اندروید |
| `app/` | برنامهٔ اندروید (Kotlin، بدون کتابخانهٔ جانبی) |

## مجوزها

کد این مخزن تحت MIT است. Motrix هم MIT است، اما APK شامل بخش‌هایی با مجوز دیگر است:

- نسخهٔ اختصاصی [aria2](https://github.com/motrixapp/aria2) تحت GPL-2.0-or-later. اگر APK را به کسی می‌دهید باید کد منبع آن را هم در دسترس بگذارید.
- چند آیکن رابط کاربری MIT نیستند. فهرست آن‌ها در `THIRD_PARTY_NOTICES.md` نسخهٔ اصلی است.

این پروژه وابسته به سازندگان Motrix نیست.
