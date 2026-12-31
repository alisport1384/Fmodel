# گسترهٔ دستورات Bash در Fmodel (Checkpoint 45)

## چرا این تغییر لازم شد

پیش از این نسخه، ابزار Bash سه محدودیت داشت که گسترهٔ واقعی دستورات را کوچک نشان می‌داد:

1. **اجرای هر نوبت فقط پنج دستور بود.** اسکریپتی که اپ خودش هر نوبت اجرا می‌کرد فقط `printf`/`uname`/`date`/`awk` را صدا می‌زد.
2. **طول اسکریپت ۸۰۰۰ نویسه** بود و شرح ابزار هم همین را به مدل می‌گفت.
3. **تنها راه اجرا، sandbox ابری** بود؛ اگر runner پیکربندی نشده بود، Bash هیچ کاری نمی‌کرد — در حالی که اندروید خودش یک userland کامل دارد.

## چه چیزی روی گوشی موجود است (و چرا می‌توان از آن استفاده کرد)

اندروید از نسخهٔ ۶ به بعد به‌جای toolbox از **toybox** استفاده می‌کند و `/system/bin/sh` (mksh در نسخه‌های قدیمی‌تر، toybox sh در نسخه‌های جدید) همیشه حاضر است. یک اپ معمولی و بدون root **اجازهٔ اجرای باینری‌های فقط‌خواندنی سیستم** را دارد؛ محدودیت W^X اندروید ۱۰ به بعد فقط فایل‌های قابل‌نوشتن اپ (`app_data_file`) را هدف می‌گیرد، نه `/system`.

منابع:
- <https://android.googlesource.com/platform/system/core/+/master/shell_and_utilities/README.md> (فهرست دقیق toybox در هر نسخهٔ اندروید)
- <https://github.com/mmatyas/pegasus-frontend/pull/1195> (تأیید اجرای `/system/bin/sh` با اپ غیر root و توضیح W^X)
- <https://github.com/GuruProduction/GURUbyUnusLumen/issues/193> و <https://dev.to/ai2th/pockr-part-2-executing-binaries-on-android-3b4k> (چرا اجرای باینری از `filesDir` ممنوع است و `nativeLibraryDir` جایش مجاز است)
- <https://developer.android.com/reference/kotlin/java/lang/Process> (`waitFor(timeout)`, `isAlive`, `destroyForcibly` از API 26 هستند)

## معماری جدید

```
bash (ابزار مدل)
   │
   ├─ policy: bashCommandAllowed()      ← فقط عملیات ویرانگرِ دستگاه مسدود می‌شود
   │
   ├─ mode=auto ──► shell.run  (native)  ← /system/bin/sh + toybox، cwd = فضای کاری
   │                    │ (اگر shell نبود)
   │                    └────► sandbox ابری (runner پیکربندی‌شده)
   ├─ mode=local ── فقط shell گوشی
   └─ mode=cloud ── فقط sandbox ابری
```

### `ShellRunner.java` (لایهٔ بومی)

- shell را با **اجرای واقعی** پیدا می‌کند (`File.canExecute()` دروغ می‌گوید: هیچ‌چیز دربارهٔ noexec یا SELinux نمی‌داند).
- اسکریپت را در فایل می‌نویسد و **اول با `sh -n` بررسی نگارشی** می‌کند؛ خطای نگارشی به‌جای اجرای نصفه، پیام دقیق می‌دهد.
- متغیرهای محیطی را از صفر می‌سازد: `PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin:…`, `HOME`, `PWD`, `TMPDIR`, `LANG`, `TERM`, `AAICL_SANDBOX=1`, `AAICL_WORKDIR` و متغیرهای دلخواه مدل (با اعتبارسنجی نام/مقدار).
- سقف زمان، سقف خروجی و پرچم‌های `timedOut`/`truncatedOut`/`truncatedErr`.
- برای سازگاری با `minSdk 23` هیچ‌کدام از `waitFor(timeout)`/`isAlive`/`destroyForcibly` را مستقیم صدا نمی‌زند (این‌ها API 26 هستند و روی اندروید ۶/۷ با `NoSuchMethodError` کرش می‌کنند): انتظار با پُل‌زدن روی `exitValue()` و kill با `destroy()` و در صورت وجود، `destroyForcibly` از طریق reflection.
- چون kill کردن shell فرزندانش را نمی‌کشد (`a | b`, `cmd &`)، بعد از kill یک `pkill -KILL -P <pid>` هم اجرا می‌شود و نتیجه در `childrenKilled` گزارش می‌شود (pid با reflection خوانده می‌شود، چون `Process.pid()` هم API 26 است).

### ابزار `bash` — پارامترها

| پارامتر | معنا |
|---|---|
| `code` (یا `command`، یا `script`) | اسکریپت POSIX sh، تا **۶۰۰۰۰ نویسه** |
| `cwd` | پوشهٔ اجرا، نسبی داخل فضای کاری |
| `env` | متغیرهای محیطی اضافی |
| `stdin` | ورودی استاندارد اسکریپت |
| `timeoutMs` | پیش‌فرض ۴۵۰۰۰، سقف ۳۰۰۰۰۰ |
| `mode` | `auto` (پیش‌فرض) / `local` / `cloud` |

خروجی شامل `stdout`, `stderr`, `exitCode`, `runner` (`device-shell` یا شناسهٔ runner ابری), `timedOut`, `truncated`, `syntaxError`, `childrenKilled`, `elapsedMs`, `utilities` و `features` است.

## چه چیزی مجاز است

لوله `|`، تغییرمسیر `>` `>>` `<` `2>&1`، heredoc `<<EOF`، حلقه‌های `for/while/until`، شرط `if/case`، توابع، زیرپوسته `( )`، جانشینی فرمان `$( )`، حساب `$(( ))`، متغیرها، glob، `&&`/`||`، اجرای پس‌زمینه با `wait`، چند‌خطی، `cwd/env/stdin`، و این ابزارها (به‌شرط نصب بودن؛ اپ فهرست واقعی را از خود شل می‌پرسد):

`awk` `sed` `grep` `egrep` `fgrep` `cut` `sort` `uniq` `tr` `wc` `head` `tail` `cat` `nl` `tac` `rev` `paste` `join` `fold` `tee` `split` `comm` `cmp` `diff` `patch` `xxd` `od` `strings` `iconv` `find` `xargs` `stat` `ls` `du` `df` `realpath` `readlink` `basename` `dirname` `mkdir` `rmdir` `cp` `mv` `ln` `touch` `chmod` `mktemp` `tar` `gzip` `gunzip` `zcat` `bzip2` `base64` `md5sum` `sha1sum` `sha256sum` `cksum` `seq` `expr` `printf` `yes` `timeout` `sleep` `date` `uname` `id` `whoami` `env` `printenv` `nproc` `ps` `pgrep` `pkill` `kill` `nohup` `setsid` `time` `file` `which` `truncate` `sync` `bc` `shuf` `toybox` `busybox`

## چه چیزی مسدود می‌ماند (و چرا)

فقط کارهایی که **خود دستگاه** را خراب می‌کنند یا کد اینترنتی بازبینی‌نشده اجرا می‌کنند:

- `mkfs*` `mke2fs` `wipefs` `fdisk` `sfdisk` `parted`
- `dd … of=/dev/…` و نوشتن روی `/dev/block/*`, `/dev/sd*`, `/dev/mmcblk*`
- `reboot` `shutdown` `poweroff` `halt` `svc power`
- `mount` `umount` `setenforce`
- `curl … | sh` و `wget … | sh`
- `sudo`
- `rm` روی ریشه‌های سیستمی (`/`, `/*`, `~`, `$HOME`, `/sdcard`, `/storage`, `/system`, `/data`, `/vendor`, `/product`, `/odm`, `/proc`, `/sys`)

`rm -rf build` یا `rm -f notes.txt` **مجاز** است؛ عمداً جلوی کارهای معمولی گرفته نمی‌شود.

هر مسدودسازی به‌صورت رویداد `bash-policy-denied` همراه با همان اسکریپت در گزارش عیب‌یابی ثبت می‌شود و به مدل هم صادقانه گفته می‌شود که چیزی اجرا نشده است.

## پروب هر نوبت (پاسخ به «چرا این‌قدر کم است؟»)

اپ هر نوبت این اسکریپت را واقعاً اجرا می‌کند و نتیجهٔ واقعی (نه ادعا) را هم به مدل و هم به گزارش می‌دهد:

- محیط: `SHELL`, `uname -s`, `uname -r`, تاریخ UTC, `pwd`, `nproc`, تعداد نویسه/واژهٔ درخواست
- حساب: `expr 6 \* 7` و اگر درخواست شامل عبارت حسابی باشد، نتیجهٔ واقعی با `awk`
- نمایش زندهٔ لوله، `awk` (جمع ستون)، `sed`، `cut`، `paste`، `base64`، `sha256sum`، `wc`, `find`, تابع، `$(( ))`
- کشف ابزارها: برای هر نام در فهرست بالا `command -v` اجرا و به‌صورت `COMMAND:<name>` گزارش می‌شود

نتیجه در رویداد `bash-probe-capabilities` و در بافتِ مدل با کلیدهای `probe.environment`, `probe.demonstrations`, `probe.availableCommands` قرار می‌گیرد.

## محدودیت‌های صادقانه

- shell با UID خود اپ اجرا می‌شود و chroot نیست: `cwd` داخل فضای کاری است، اما یک اسکریپت عمداً نوشته‌شده می‌تواند مسیر مطلق هم بنویسد. خط دفاعی، سیاست بالا + دروازهٔ intent کاربر + گزارش رویدادهاست. برای جداسازی کامل، اجرا باید در فرایند/سندباکس جدا باشد (کار آینده).
- ابزارهایی که در نسخهٔ toybox دستگاه نیستند (مثلاً `bc`, `xxd`, `toybox` روی بعضی رام‌ها) گزارش می‌شوند، نه ادعا. فهرست واقعی با `shell.capabilities` گرفته می‌شود.
- روی دستگاه واقعی تست نشده است (این محیط امولاتور ندارد)؛ منطق اجرا با ۵۰ تست واقعی JVM روی shell میزبان و ۲۷ تست لایهٔ JS روی اجرای واقعی پوشش داده شده است.
