![ProBearVPN Banner](docs/banner.jpg)

# ProBearVPN

<p align="center">
  <strong>کلاینت دسکتاپ ضدسانسور برای اینترنت محدود ایران — بازنویسی‌شده برای دسکتاپ از <a href="https://github.com/Qorvhex/QobearVPN">Qorvhex/QobearVPN</a> با اتصال سریع و پایدار به سرورهای Proton و TunnelBear</strong>
</p>

<p align="center">
  <a href="README.en.md">English README</a> ·
  <a href="https://github.com/Qorvhex/QobearVPN">ریپوی اصلی (QobearVPN)</a> ·
  <a href="LICENSE">لایسنس Apache 2.0</a>
</p>

---

## معرفی

**ProBearVPN** نسخه بازنویسی‌شده و بهینه‌شده برای **دسکتاپ** (ویندوز، مک‌اواس و لینوکس) بر پایه پروژه متن‌باز [Qorvhex/QobearVPN](https://github.com/Qorvhex/QobearVPN) است. این کلاینت به‌طور ویژه برای شرایط **اینترنت محدود ایران** طراحی شده تا بدون دردسر و با سرعت بالا به سرورهای **Proton VPN**، **TunnelBear** و همچنین پروفایل‌های شخصی (`.ovpn` / `.zip`) متصل شود.

---

## ویژگی‌ها و قابلیت‌های نسخه دسکتاپ

### 🚀 هسته بومی OpenVPN 3 و ضدسانسور
- **دیمون بومی C++20 (`qobear-daemon`)**: پیاده‌سازی بومی هسته OpenVPN 3 برای ویندوز (Wintun + Named Pipe)، مک‌اواس و لینوکس (Unix Domain Socket) با پایداری و سرعت بالا.
- **ضدسانسور قوی (`SplitBypassRelay`)**: رله محلی مبتنی بر TCP با تکه‌تکه‌سازی بسته اولیه TLS و زمان‌بندی تصادفی برای عبور از فیلترینگ و DPI سنگین.
- **پشتیبانی از Proton و TunnelBear + پروفایل شخصی**: اتصال سریع به سرورهای **Proton VPN** و **TunnelBear** به‌همراه پشتیبانی از وارد کردن دسته‌ای فایل‌های `.ovpn` و آرشیو `.zip` با اعتبارسنجی امنیتی X.509.
- **جلوگیری از نشت DNS و IPv6**: هدایت امن DNS انتخابی (`Cloudflare`، `Quad9`، `AdGuard`، DNS سرور یا IPv4 دلخواه) و مسدودسازی نشت IPv6 هنگام فعال‌بودن VPN.

### 🌍 مدیریت سرورها و تست پینگ واقعی
- **تست پینگ واقعی با هندشیک TLS**: سنجش تأخیر واقعی سرورها (تکی یا دسته‌ای) و انتخاب خودکار سریع‌ترین سرور سالم.
- **فیلتر و مدیریت هوشمند**: دسته‌بندی **همه**، **برگزیده‌ها**، **سالم‌ها** و **شخصی** به‌همراه پنجره ورود امن برای پروفایل‌های نیازمند نام کاربری و رمز عبور.

### 🔀 مسیریابی هوشمند (Geo-Bypass)
- **بایپس کشوری دقیق**: عبور مستقیم ترافیک داخلی **ایران (IR)**، **چین (CN)** و **روسیه (RU)** یا حالت **تونل کامل جهانی (Global)**.
- **بایپس شبکه محلی (LAN)**: دسترسی مستقیم به تجهیزات شبکه داخلی و روتر بدون نیاز به قطع VPN.

### 🔐 امنیت و رابط کاربری دسکتاپ
- **حافظه امن دسکتاپ (`DesktopVaultStorage`)**: رمزنگاری اطلاعات اکانت‌ها و پروفایل‌های ذخیره‌شده به‌صورت محلی؛ اطلاعات شما هرگز به سرورهای شخص ثالث ارسال نمی‌شود.
- **رابط کاربری دوزبانه (فارسی راست‌به‌چپ با فونت Vazirmatn و انگلیسی)**: طراحی تیره و روشن با پشتیبانی از System Tray برای دسترسی سریع.

---

## نصب و اجرا روی دسکتاپ

### ویندوز (Windows x64)
فایل نصب‌کننده `ProBearVPN-Setup-<version>-win-x64.exe` را اجرا کنید. سرویس `QobearVpnDaemon` به‌صورت خودکار نصب و راه‌اندازی می‌شود.

### مک‌اواس (macOS arm64 / x64)
فایل `.dmg` را باز کرده و `ProBearVPN.app` را به پوشه `/Applications` منتقل کنید. در صورت نمایش هشدار Gatekeeper، دستور زیر را در ترمینال اجرا کنید:

```bash
xattr -cr /Applications/ProBearVPN.app
```

### لینوکس (Linux x64)
پکیج `.deb` را نصب کنید:

```bash
sudo apt install ./probearvpn_<version>_amd64.deb
```

---

## ساخت از سورس (Build from Source)

```bash
# کامپایل نسخه دسکتاپ
./gradlew.bat :desktopApp:compileKotlinJvm -PskipNativeBuild=true --console=plain

# اجرای نسخه دسکتاپ
./gradlew.bat :desktopApp:run -PskipNativeBuild=true

# ساخت پکیج نصبی ویندوز (نیازمند Inno Setup 6 و ابزارهای بیلد دیمون)
powershell -ExecutionPolicy Bypass -File packaging/windows/build-installer.ps1 -Version 1.2.0
```

---

## قدردانی و لایسنس (Credits & License)

- این پروژه نسخه بازنویسی‌شده برای دسکتاپ از ریپازیتوری **[Qorvhex/QobearVPN](https://github.com/Qorvhex/QobearVPN)** است. تمام اعتبار طراحی اولیه و هسته اصلی متعلق به **Qorvhex** می‌باشد.
- منتشرشده تحت لایسنس **[Apache License 2.0](LICENSE)**.
