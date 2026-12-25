# ProxyBridge

اشتراک‌گذاری فیلترشکن گوشی اندروید (بدون روت) روی هاتسپات برای آیفون و سایر دستگاه‌ها — سازگار با **اندروید ۶ تا ۱۰ و بالاتر** (تست‌شده روی **Huawei Nova 7i / EMUI 10 / Android 10**).

## امکانات
- سرور **HTTP / HTTPS** (پشتیبانی از `CONNECT` tunnel) روی پورت پیش‌فرض `8080`
- تولید خودکار فایل **PAC** (`http://<IP>:8080/proxy.pac`) و صفحه وضعیت وب روی `/`
- سرور **SOCKS5** (مطابق RFC 1928، پشتیبانی از IPv4 / دامنه / IPv6) روی پورت پیش‌فرض `1080`
- **حالت پل به پورت داخلی فیلترشکن (Upstream Bridge)** + اسکن خودکار پورت‌های داخلی VPN (`10810` Arman VPN / Xray، `10808` v2rayNG، `2334` Hiddify و...)
- سرویس پس‌زمینه (`ForegroundService` + `WakeLock` + `WifiLock`) و راهنمای تنظیم باتری هواوی (EMUI 10)
- بدون هیچ وابستگی به Google Play Services (سازگار با گوشی‌های هواوی HMS)

## راهنمای سریع استفاده با Arman VPN روی اندروید ۱۰
1. در تنظیمات فیلترشکن بخش **Per-app proxy**، حالت **Bypass selected apps** را انتخاب کرده و تیک **`ProxyBridge`** را بزنید؛ سپس فیلترشکن را یک بار قطع و وصل کنید.
2. داخل **ProxyBridge** گزینه **حالت پل به پورت داخلی فیلترشکن (Upstream)** را روی پورت `10810` (یا نتیجه «اسکن خودکار») روشن بگذارید و **شروع اشتراک‌گذاری** را بزنید.
3. در **آیفون**:
   - **Wi-Fi Manual Proxy:** آدرس `192.168.43.1` و پورت `8080`
   - **Wi-Fi Automatic (PAC):** `http://192.168.43.1:8080/proxy.pac`
   - **V2Box / Shadowrocket / Streisand (SOCKS5):**
     `socks://192.168.43.1:1080#ProxyBridge`

## بیلد
```powershell
$env:JAVA_HOME = "C:\Program Files\...\jdk-17"
gradle testDebugUnitTest assembleDebug
```
