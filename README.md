# CallSync — نظام متابعة ومزامنة سجل المكالمات بموافقة صريحة

مشروع كامل لشركات المبيعات/الدعم الفني (CRM) أو الرقابة الأسرية الشفافة، يتيح ربط أجهزة **Android** بلوحة تحكم ويب عربية **فقط بعد موافقة صريحة من صاحب الجهاز** وإدخال رمز إقران مؤقت مع إشعار دائم ظاهر على الهاتف.

> **تنبيه مهم حول الخصوصية والشفافية:**
> * التطبيق ظاهر بالكامل ويُظهر إشعاراً دائماً عند تفعيل المزامنة مع أزرار **إيقاف مؤقت** و**مزامنة الآن**.
> * يُرسل فقط: رقم الهاتف، الاسم المحفوظ (إن وُجد)، نوع المكالمة (واردة/صادرة/فائتة/مرفوضة)، المدة، والتوقيت.
> * لا يسجل الصوت، ولا يقرأ الرسائل، ولا يتتبع الموقع.
> * نظام **iOS** لا يسمح لتطبيقات الطرف الثالث بقراءة سجل المكالمات، لذلك التطبيق مخصص لـ **Android** فقط.

---

## مكونات المشروع

```
call-sync-system/
├── backend/
│   ├── app.py                  # خادم FastAPI + قاعدة بيانات SQLite + مصادقة الأجهزة والمسؤول
│   ├── requirements.txt        # اعتماديات Python
│   └── static/
│       ├── index.html          # لوحة التحكم العربية (RTL)
│       ├── styles.css          # التصميم المتجاوب
│       └── app.js              # منطق الواجهة، الفلاتر، رموز الإقران، التصدير
└── android/
    ├── settings.gradle.kts
    ├── build.gradle.kts
    ├── gradle.properties
    └── app/
        ├── build.gradle.kts
        └── src/main/
            ├── AndroidManifest.xml
            ├── java/com/callsync/agent/
            │   ├── MainActivity.kt       # شاشة الموافقة الصريحة والربط وحالة المزامنة
            │   ├── CallSyncService.kt    # خدمة Foreground ظاهرة مع إشعار دائم
            │   ├── CallLogReader.kt      # قراءة بيانات المكالمات الجديدة فقط
            │   ├── ApiClient.kt          # الاتصال بـ REST API
            │   ├── ConsentPrefs.kt       # حفظ حالة الموافقة والربط محلياً
            │   └── BootReceiver.kt       # استئناف الخدمة بعد إعادة التشغيل إذا كانت الموافقة مفعلة
            └── res/
                ├── layout/activity_main.xml
                ├── values/{strings,colors,themes}.xml
                ├── drawable/ic_phone_sync.xml
                └── xml/network_security_config.xml
```

---

## 1. تشغيل الخادم ولوحة التحكم (Backend + Web Dashboard)

```bash
cd /home/antigravity/call-sync-system/backend
python3 -m pip install -r requirements.txt

# عيّن كلمة مرور خاصة بك قبل التشغيل في بيئة حقيقية:
export CALLSYNC_ADMIN_PASSWORD="your-strong-password"

uvicorn app:app --host 0.0.0.0 --port 8000
```

* افتح لوحة التحكم في المتصفح على: `http://localhost:8000`
* كلمة المرور الافتراضية للتجربة المحلية فقط: `callsync-admin`
* لتجربة الواجهة سريعاً دون ربط هاتف بعد، اضغط **«تحميل بيانات تجريبية»** من الشاشة الفارغة.

### أهم نقاط الـ API

| المسار | الوصف |
|---|---|
| `POST /api/admin/login` | تسجيل دخول المسؤول (جلسة بكوكي `HttpOnly` + Bearer Token) |
| `POST /api/pairing-codes` | إنشاء رمز إقران مؤقت يستخدم مرة واحدة (15 دقيقة) |
| `POST /api/devices/pair` | ربط جهاز Android (يشترط `consent_accepted: true`) |
| `POST /api/calls` | رفع دفعة مكالمات (يمنع التكرار عبر `external_id`) |
| `POST /api/devices/heartbeat` | تحديث حالة الجهاز (`active` / `paused`) |
| `POST /api/devices/unpair` | إلغاء الربط من طرف صاحب الجهاز نفسه |
| `GET /api/calls` | استعراض وتصفية سجل المكالمات مع الترقيم (Pagination) |
| `GET /api/calls/export` | تصدير CSV بترميز UTF-8 BOM متوافق مع Excel للعربية |
| `DELETE /api/devices/{id}` | إلغاء ربط جهاز وإبطال رمزه فوراً (مع خيار `?delete_calls=true`) |

---

## 2. فتح وبناء تطبيق Android

1. افتح مجلد `call-sync-system/android` داخل **Android Studio**.
2. انتظر مزامنة Gradle، ثم شغّل التطبيق على جهاز حقيقي أو محاكي (**Android 8.0 / API 26** أو أحدث).
3. عند تجربة المحاكي مع الخادم المحلي استخدم الرابط الافتراضي: `http://10.0.2.2:8000`.
4. من لوحة التحكم أنشئ رمز إقران مؤقت، ثم أدخله في التطبيق وعلّم على مربع الموافقة الصريحة وامنح صلاحيتي `READ_PHONE_STATE` و`READ_CALL_LOG`.

---

## ملاحظات مهمة قبل النشر الفعلي (Production)

1. **استخدم HTTPS دائماً:** تم ضبط `network_security_config.xml` لمنع الاتصال غير المشفر خارج `10.0.2.2` و`localhost` و`127.0.0.1`.
2. **تشفير رمز الجهاز محلياً:** استبدل `SharedPreferences` في `ConsentPrefs.kt` بـ `EncryptedSharedPreferences` أو Android Keystore.
3. **سياسة Google Play:** صلاحية `READ_CALL_LOG` مقيّدة بشدة في Google Play؛ التطبيقات الداخلية للشركات تُوزّع عادةً كـ **Enterprise / MDM / Private APK** خارج المتجر العام، أو تُصمَّم كتطبيق هاتف افتراضي.
4. **تغيير كلمة مرور المسؤول:** لا تترك `CALLSYNC_ADMIN_PASSWORD` على القيمة الافتراضية أبداً على خادم متاح عبر الإنترنت.
