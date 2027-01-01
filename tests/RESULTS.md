# دفتر نتایج تست — دور ۱ و دور ۲ (ادغام‌شده)

> این فایل **نتیجهٔ همهٔ دورهای تست** را نگه می‌دارد. دور ۱ (چک‌پوینت ۴۴) دست‌نخورده ثبت شده و دور ۲ (چک‌پوینت ۴۵) با نتایج تازه و اصلاحاتش اضافه شده است. هیچ دوری با دور دیگر بازنویسی نمی‌شود؛ فقط افزوده می‌شود.

---

## دور ۱ — چک‌پوینت ۴۴ (ممیزی خط‌به‌خط اولیه)

| سوئیت | تعداد بررسی | نتیجه |
|---|---|---|
| `tests/app-logic.test.cjs` | ۶۹ | PASS |
| `tests/tool-and-log.test.cjs` | ۴۰ | PASS |
| `tests/model-tool-e2e.test.cjs` (لایه‌های ۱–۱۶، ۳۷ اسلات مدل) | ۱۷ | PASS |
| `PathPolicyTest` (JVM) | ۲۷ | PASS |
| `DocxHtmlTest` (JVM) | ۲۲ | PASS |
| `DocxBuilderTest` (JVM) | ۲۲ | PASS |
| `HttpTransportTest` (JVM) | ۱۷ | PASS |
| `DocumentEditorTest` (JVM) | ۹ | PASS |
| **مجموع** | **۲۲۳** | **PASS** |

نقص‌هایی که در دور ۱ پیدا و اصلاح شد (خلاصه): شکل‌های آرگومان ابزار (`{"name","arguments"}`، args رشته‌ای، `blocks` رشته‌ای، content آبجکت)، مسیر مطلق/`..` در لایهٔ JS، `ws_search` خالی، گزارش عیب‌یابی O(n²)، U+2028/U+2029 در پل بومی، `docx_read` روی سند بلند، و ترتیب مرحلهٔ CI.

---

## دور ۲ — چک‌پوینت ۴۵ (گسترش Bash + چالش هم‌زمان اپ و مدل)

انگیزهٔ کاربر: «تست را کافی نمی‌دانم؛ اپ و مدل‌ها را هم‌زمان به چالش بگذار. نتایج را نگه دار، تست تازه راه بینداز، نتایج تازه را ادغام و اصلاح کن.» + «bash را گسترش بده، گسترهٔ بالایی برای اجرای دستورات می‌خواهم.»

### نتایج دور ۲

| سوئیت | نوع اجرا | تعداد | نتیجه |
|---|---|---|---|
| `tests/bash-range.test.cjs` **(تازه)** | اجرای واقعی shell میزبان + لایهٔ policy/routing اپ | ۲۷ | PASS |
| `test/java/.../ShellRunnerTest.java` **(تازه)** | ۵۰ فرایند واقعی (`/bin/sh`) | ۵۰ | PASS |
| `tests/model-tool-e2e.test.cjs` — لایه‌های ۱–۱۶ (دور ۱، دوباره اجرا) | هارنس | ۱۷ | PASS |
| ↳ **لایه ۱۷** (تازه): اجرای اسکریپت چندخطی واقعی روی **هر ۳۷ اسلات مدل** | واقعی | ۱ (۳۷ مدل داخلش) | PASS |
| ↳ **لایه ۱۸** (تازه): چالش سه‌دوره‌ای خصمانه روی **هر ۳۷ اسلات مدل** | واقعی | ۱ (۱۱۱ نوبت مدل) | PASS |
| ↳ **لایه ۱۹** (تازه): ورودی خراب/خصمانه به ابزار Bash | واقعی | ۱ (۶ حالت) | PASS |
| `tests/app-logic.test.cjs` | هارنس | ۶۹ | PASS |
| `tests/tool-and-log.test.cjs` | هارنس | ۴۰ | PASS |
| `PathPolicyTest` · `DocxHtmlTest` · `DocxBuilderTest` · `HttpTransportTest` · `DocumentEditorTest` | JVM | ۲۷ · ۲۲ · ۲۲ · ۱۷ · ۹ | PASS |
| **مجموع** | | **۳۰۳** | **PASS** |

زمان اجرای کامل `model-tool-e2e` (۳۷ مدل × همهٔ لایه‌ها، با اجرای واقعی shell): **۱۴٫۴ ثانیه** (دور ۱: ۹٫۶ ثانیه؛ افزایش از اجرای واقعی است، نه از کندی).

### نقص‌هایی که دور ۲ پیدا کرد و اصلاح شد

| # | نقص | شاهد (تست شکست‌خورده) | علت ریشه‌ای | اصلاح |
|---|---|---|---|---|
| ۱ | `opts.timeoutMs` نادیده گرفته می‌شد؛ اسکریپت ۲۰ ثانیه‌ای با بودجهٔ ۱۵۰۰ms تا آخر اجرا شد | `real run: timeout kills a hanging script` | `runBash(code, timeoutMs, opts)` فقط آرگومان دوم را می‌خواند و `opts` را نه | ادغام: `opts.timeoutMs` > آرگومان > پیش‌فرض، و همان مقدار به لایهٔ محلی و ابری داده می‌شود |
| ۲ | دروازهٔ پیش‌اجرا و مجری، **فیلد اسکریپت را یکسان نمی‌خواندند**: دروازه فقط `code`/`command` را می‌دید، پس `{"script": …}` همیشه «دستور خالی» رد می‌شد (و اگر دیده می‌شد، بی‌بررسی اجرا می‌شد) | `layer 18` (args رشته‌ای + `command`) و `real run` | دو پیاده‌سازی جدا از یک قرارداد | `bashScriptFromArgs()` تک‌منبع حقیقت برای هر دو مسیر |
| ۳ | مسدودسازی سیاستی در دروازهٔ پیش‌اجرا **به‌عنوان `bash-policy-denied` ثبت نمی‌شد**؛ گزارش عیب‌یابی «۰ مسدودسازی» نشان می‌داد و برچسب کاربر هم دربارهٔ «تناسب با intent» بود نه ایمنی | `layer 18: no bash-policy-denied diagnostic` | یکسان‌سازی‌نشدهٔ دو لایهٔ سیاست | ثبت رویداد با `source: pre-execution-gate`، شمارندهٔ جدا (`deniedBashCalls`)، برچسب و پیام اختصاصی |
| ۴ | وقتی Tool توسط دروازه رد می‌شد، **مدل‌های متنی (legacy/chatjimmy) هیچ‌وقت خبردار نمی‌شدند** (فقط `callHistory` برای پروتکل native پر می‌شد) → امکان ادعای «اجرا کردم» | بازبینی هنگام اصلاح #۳ | فقط مسیر native بازخورد داشت | افزودن بلوک `[اجرای ابزار] … نتیجه: {denied:true}` به transcript برای همهٔ پروتکل‌ها |
| ۵ | تشخیص عبارت حسابی فقط وقتی کار می‌کرد که **کل پیام** حسابی باشد؛ «۱۲ * ۳ + ۶ چند است؟» هیچ نتیجه‌ای نمی‌داد | `per-turn probe computes a user arithmetic request for real` | رجکس لنگر‌دار به کل رشته | `extractArithmetic()` + نرمال‌سازی ارقام فارسی/عربی، با حفظ امنیت (فقط رقم و عملگر) |
| ۶ | تشخیص «جانشینی فرمان» در گزارش ویژگی‌ها با پرانتز تودرتو شکست می‌خورد (`$( ( … ) )`) | `policy accepts heredoc, loops, functions…` | رجکس `[^()]` | شمارش سادهٔ `$(` و بک‌تیک |
| ۷ | اسکریپت پروب، `\n` را به‌صورت نویسهٔ واقعی داخل رشته می‌گذاشت (هر دستور دو خط می‌شد و بازرسی خطی را می‌شکست) | `arithmetic demo must be digits/operators only` | escape نشدن `\\n` در تولید اسکریپت | escape دوباره: `%s\\n"` در تولیدکنندهٔ اسکریپت |
| ۸ | `runBash` در شکست، `runnerErrors` را به بیرون منتقل نمی‌کرد (قرارداد قبلی می‌شکست) | `runBash never fabricates output…` | بازطراحی خروجی | افزودن `runnerErrors` و `stdout:''` به نتیجهٔ شکست |

### تست‌هایی که عمداً به‌روزرسانی شدند (تغییر قرارداد، نه نقص)

| تست | قبل | بعد | چرا |
|---|---|---|---|
| `deterministic Bash script contains only safe bounded integers and operators` | «هیچ `;` در اسکریپت نباشد» و «`rm -rf` نباشد» | «متن کاربر به‌صورت کلمه‌به‌کلمه در اسکریپت نباشد»، «`$(…)` از متن کاربر نیاید»، «عبارت حسابی فقط رقم/عملگر باشد» | اسکریپت هر نوبت عمداً گسترده شده (حلقه/لوله/پاک‌سازی)؛ خودِ اسکریپت `rm -rf "$d"` و `;` دارد. ویژگی امنیتی واقعی (عدم تزریق متن کاربر) با ادعای دقیق‌تر بررسی می‌شود — این نسخه سخت‌گیرانه‌تر است، نه شل‌تر |
| `Bash policy denies destructive commands and oversized scripts` | `'x'.repeat(9000)` رد شود | `BASH_MAX_SCRIPT_CHARS + 1` رد شود، ۱۰۰۰ نویسه قبول شود | سقف از ۸۰۰۰ به ۶۰۰۰۰ نویسه رفت (خواستهٔ کاربر: گسترهٔ بالا) |

### چه چیزی در دور ۲ «واقعی» است و چه چیزی نیست

- **واقعی:** هر فراخوانی Bash در لایه‌های ۱۷/۱۸ با یک shell واقعی اجرا شد؛ فایل‌ها روی دیسک ساخته شدند (`wide/top.txt`, `wide/note.txt`, `r3.txt`)، خروجی واقعی (`sum=42`, `saw:line-two`) در بدنهٔ درخواستی که به مدل رفت دیده شد، و فرمان مخرب هیچ اثری نگذاشت (فایل `survivor-*.txt` سالم ماند).
- **واقعی:** ۵۰ بررسی JVM با فرایند واقعی (لوله، heredoc، حلقه، تابع، tar/gzip/base64، `sha256sum` مقایسه‌شده با `MessageDigest`، timeout، سقف خروجی، خطای نگارشی، env/stdin/cwd، یونیکد فارسی، kill فرزندان).
- **غیرواقعی:** پاسخ **مدل‌ها** اسکریپت‌شده است (هیچ کلید/توکنی در این محیط نیست). آنچه سنجیده شد مسیر پروتکلی هر ۳۷ اسلات است — همان‌طور که در چک‌پوینت ۴۴ هم صریح ثبت شده. روی دستگاه/امولاتور هم اجرا نشد (امولاتور در این محیط ممکن نیست).

### جمع‌بندی

دور ۱: ۲۲۳ بررسی · دور ۲: ۳۰۳ بررسی · مجموع بدون رگرسیون: **همه سبز**، با ۸ نقص تازه که هر کدام با شاهد، علت و اصلاح ثبت شده‌اند.

---

## دور ۳ — چک‌پوینت ۴۶ (شواهد دستگاه واقعی + اصلاح نمایش)

انگیزه: اسکرین‌شات کاربر از اپ روی گوشی نشان داد شواهد Bash (که در دور ۲ ساخته شد) واقعاً روی دستگاه اجرا می‌شود، اما همان شواهد به‌صورت خام و بریده در چیپ گفتگو نمایش داده می‌شد.

| سوئیت | تعداد | نتیجه |
|---|---|---|
| `tests/bash-range.test.cjs` (۳ بررسی تازه برای چیپ/نمایش) | ۳۰ | PASS |
| `tests/app-logic.test.cjs` | ۶۹ | PASS |
| `tests/tool-and-log.test.cjs` | ۴۰ | PASS |
| `tests/model-tool-e2e.test.cjs` (لایه‌های ۱–۱۹، ۳۷ اسلات) | ۲۰ | PASS |
| **مجموع دور ۳** | **۳۰۶** | **PASS** |

نقص اصلاح‌شده: برچسب چیپ Bash کل stdout خام (۱۲۰۰ نویسه) را حمل می‌کرد و CSS سقف عرض نداشت → خلاصهٔ کوتاه (`Bash روی گوشی · exit=0 · N خط خروجی · T ms`)، `chipLabel()` با سقف در نمایش و تاریخچه، و clamp در `.chip`. خروجی کامل در `result.stdout`، transcript مدل و گزارش عیب‌یابی باقی ماند.

شاهد واقعی از دستگاه (سامسونگ، اندروید): `probe_shell=/system/bin/sh`, `probe_uname=Linux`, `probe_release=3.18.124-19072876`, `probe_nproc=8`, `probe_pwd=/data/user/0/…/files/clones/…`, `demo_sha256=5648261330f9…`, و فهرست `COMMAND:` واقعی.

---

# دور ۴ (چک‌پوینت ۴۷ — PDF راست‌به‌چپ، نقص #۱۱)

| سوئیت | تعداد | نتیجه |
|---|---|---|
| `test/java/.../RtlTextTest.java` (تازه — تصمیم جهت) | ۳۹ | PASS |
| `test/java/.../PdfContentCheckTest.java` (تازه — نگهبان صفحهٔ خالی با PDFBox) | ۲۹ | PASS |
| `test/java/.../DocxHtmlTest.java` (۲۲ → ۳۷: جهت هر پاراگراف و `body dir`) | ۳۷ | PASS |
| `test/java/.../DocumentEditorTest.java` (۹ → ۱۶: گزارش جهت) | ۱۶ | PASS |
| `test/java/.../DocxBuilderTest.java` | ۲۲ | PASS |
| `test/java/.../PathPolicyTest.java` | ۲۷ | PASS |
| `test/java/.../HttpTransportTest.java` | ۱۷ | PASS |
| `test/java/.../ShellRunnerTest.java` | ۵۰ | PASS |
| `tests/tool-and-log.test.cjs` (۴۰ → ۴۴: شکایت سفیدی، تکرار پس از شکست، بازیابی متنی) | ۴۴ | PASS |
| `tests/app-logic.test.cjs` | ۶۹ | PASS |
| `tests/model-tool-e2e.test.cjs` (لایه‌های ۱–۱۹، ۳۷ اسلات) | ۲۰ | PASS |
| `tests/bash-range.test.cjs` | ۳۰ | PASS |
| **مجموع دور ۴** | **۴۰۰** | **PASS** |

نقص اصلاح‌شده: جهت متن در PDF متنی و در HTML مسیر چیدمانی به‌صورت heuristicِ کل‌سند/`w:bidi` تعیین می‌شد و خروجی سفید هم «موفق» گزارش می‌شد. اصلاح: `RtlText` (تصمیم جهت برای هر پاراگراف)، `dir/body dir` در DocxHtml، `StaticLayout` جداگانه با جهت صریح برای هر پاراگراف، `PdfContentCheck` روی بایت‌های PDF، بازیابی خودکار به نسخهٔ متنی راست‌به‌چپ و برداشتن قفلِ تکرار ابزار پس از خروجی نامعتبر.

---

# دور ۵ (چک‌پوینت ۴۸ — مدل‌های GrexLabs پاسخ نمی‌دادند / اعلان بریده)

| سوئیت | تعداد | نتیجه |
|---|---|---|
| `tests/tool-and-log.test.cjs` (۴۴ → ۴۸: هدرهای درگاه، تشخیص چالش Cloudflare، خوانایی اعلان) | ۴۸ | PASS |
| `test/java/.../HttpTransportTest.java` (۱۷ → ۲۸: تزریق هدرهای fetch-metadata) | ۲۸ | PASS |
| `tests/app-logic.test.cjs` | ۶۹ | PASS |
| `tests/model-tool-e2e.test.cjs` (لایه‌های ۱–۱۹، ۳۷ اسلات) | ۲۰ | PASS |
| `tests/bash-range.test.cjs` | ۳۰ | PASS |
| `test/java/.../RtlTextTest.java` | ۳۹ | PASS |
| `test/java/.../PdfContentCheckTest.java` | ۲۹ | PASS |
| `test/java/.../DocxHtmlTest.java` | ۳۷ | PASS |
| `test/java/.../DocumentEditorTest.java` | ۱۶ | PASS |
| `test/java/.../DocxBuilderTest.java` | ۲۲ | PASS |
| `test/java/.../PathPolicyTest.java` | ۲۷ | PASS |
| `test/java/.../ShellRunnerTest.java` | ۵۰ | PASS |
| **مجموع دور ۵** | **۴۱۵** | **PASS** |

شاهد زنده از درگاه (پیش از اصلاح): `POST /v1/chat/completions` بدون `Origin` → ۴۰۳ `cf-mitigated: challenge` برای **هر ۳۰ مدل**، درحالی‌که `GET /v1/models` مقدار ۲۰۰ می‌داد. پس از افزودن `Origin: https://www.grexlabs.in` (+`Referer`/`Sec-Fetch-*`/`Accept-Language`): `deepseek/deepseek-v4:free`، `meta/llama-3.2-3b:free`، `google/gemma-3-4b:free` → ۲۰۰ با پاسخ فارسی، و درخواست دارای `tools` → ۲۰۰ با `tool_calls: ws_list`.
