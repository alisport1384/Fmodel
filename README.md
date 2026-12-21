# Fmodel

اپ Android فارسی مبتنی بر Java و WebView، بر پایهٔ AAICLapp. این ریپو در حال توسعه است.

## مدل‌ها

DeepSeek و GLM در جایگاه‌های ۱ و ۲ قرار دارند. سرویس‌های OpenAI-compatible به‌صورت دستی از تنظیمات قابل تعریف‌اند. هویت مدل‌های ۳ تا ۵ به‌دلیل نامشخص‌بودن هنوز تعیین نشده؛ مقادیر پیش‌فرض، ادعای شناسایی آن مدل‌ها نیستند.

## پیکربندی امن

- `MODEL_CONFIG`: JSON (یا Base64 از JSON) برای مدل‌های سفارشی؛ قالب `{ "models": [{"label":"3", "origin":"https://…", "path":"/v1/chat/completions", "key":"…", "protocol":"openai", "modelId":"…"}] }`.
- `TAVILY_API_KEY`: اختیاری؛ برای buildهای CI از GitHub Actions Secret استفاده شود.
- پیکربندی build-time در `app/src/main/assets/web/config.json` تولید و در `.gitignore` مستثنا شده است. کلیدها نباید در سورس/commit قرار گیرند.

> کلید جاسازی‌شده در APK قابل استخراج است؛ برای استفادهٔ تولیدی، پراکسی سمت سرور و secret مدیریت‌شده امن‌تر است.

## Build و آزمون

Workflow اندروید دو artifact مستقل برای `arm64-v8a` و `armeabi-v7a` می‌سازد. همچنین می‌توان محلی اجرا کرد:

```bash
python3 tools/inject_config.py
node --check app/src/main/assets/web/app.js
node tests/app-logic.test.cjs
# نیازمند Android SDK و Gradle 8.9:
gradle assembleDebug
```

برای build دستی بدون secret، `config.json` شامل مدل‌های تعبیه‌شده در رابط خواهد بود. RAG تا ورود endpoint سازگار در تنظیمات غیرفعال می‌ماند. تولید ویدیو خاموش است تا هیچ API پولی فراخوانی نشود. To-do فهرست دستورالعمل‌های دستی است و زمان‌بندی ندارد.
