# aiops-orchestrator

هسته‌ی یک پلتفرم AIOps درون‌سازمانی: لاگ برنامه‌ها را دریافت می‌کند، خطای واقعی را از نویز جدا می‌کند و (در نقشه راه) از یک LLM **محلی** علت ریشه‌ای و راه‌حل را می‌پرسد. هیچ داده‌ای از شبکه سازمان خارج نمی‌شود.

> English version: [README_EN.md](README_EN.md) · مستندات طراحی: [`docs/`](docs) (PRD، SDD، مشخصات API، امنیت، ADR)

**فناوری:** Java 25 · Spring Boot 4.2 · PostgreSQL + Liquibase · Kafka · Grafana Loki · gRPC/Protobuf

## وضعیت فعلی

| قابلیت | وضعیت |
|---|---|
| دریافت لاگ با OTLP/HTTP (`/v1/logs`، Protobuf و JSON، gzip) | ✅ کامل و سرتاسری تست‌شده |
| دریافت لاگ از Kafka (متن ساده، JSON، ECS اسپرینگ بوت) | ✅ کامل و سرتاسری تست‌شده |
| برچسب‌گذاری هوشمند و ارسال دسته‌ای به Loki | ✅ کامل |
| محافظت با API-Key و متریک Prometheus | ✅ کامل |
| بافر حلقوی زمینه برای هر سرویس و استخراج امضای خطا | ✅ کامل |
| کلاینت لایه ۱ (`aiops-laya-detector`، gRPC) با deadline، circuit breaker و فیلتر قواعد جایگزین | ✅ کامل و سرتاسری تست‌شده |
| ثبت حادثه (یکتا بر اساس سرویس + امضا، شمارنده اتمیک) | ✅ کامل و سرتاسری تست‌شده |
| ریشه‌یابی با LLM محلی (لایه ۲، Spring AI + Ollama، فعلاً فقط انگلیسی، تا ۳ نوبت با `NEED_MORE_LOGS`) | ✅ کامل و سرتاسری تست‌شده روی Ollama واقعی |
| کیفیت ورودی ریشه‌یابی: فشرده‌سازی استک‌تریس، حقایق کلیدی، جداسازی خطاهای بی‌ربط، بنچمارک اختیاری کیفیت | ✅ کامل (بنچمارک ۶ از ۸ → ۸ از ۸ روی `qwen2.5-coder:7b`، توضیح در ادامه) |
| داشبورد حوادث در Grafana | ✅ کامل (`aiops-observability`) |
| ماسک اطلاعات حساس پیش از ارسال به LLM، خروجی فارسی تحلیل، مقایسه مدل‌ها | ⏳ برنامه‌ریزی‌شده |

## ریپازیتوری‌های مرتبط

| ریپو | نقش |
|---|---|
| `aiops-orchestrator` | همین ریپو، هسته هماهنگ‌کننده |
| `aiops-observability` | Docker Compose شامل PostgreSQL، Kafka، Loki و Grafana |
| `aiops-demo-client` | برنامه دمو که لاگ عادی و خطای واقعی را با OTLP می‌فرستد |
| `aiops-laya-detector` | طبقه‌بندی سریع لایه ۱ با gRPC (NORMAL در برابر ERROR) |

## اجرای سریع

پیش‌نیاز: JDK 25 و Docker.

```bash
# ۱. زیرساخت (Postgres :5432, Kafka :9092, Loki :3100, Grafana :3000)
cd ../aiops-observability && docker compose up -d

# ۱b. detector لایه ۱ روی :50051 (راهنما: ../aiops-laya-detector/README.md). اختیاری است؛ بدون آن فیلتر قواعد محلی استفاده می‌شود.

# ۲. orchestrator روی :8080 (Liquibase در اولین اجرا schema را می‌سازد)
cd ../aiops-orchestrator
AIOPS_API_KEY=change-me ./mvnw spring-boot:run

# ۳. کلاینت دمو روی :8081 که لاگ به orchestrator می‌فرستد
cd ../aiops-demo-client
MANAGEMENT_OPENTELEMETRY_LOGGING_EXPORT_OTLP_HEADERS_AUTHORIZATION="Bearer change-me" ./mvnw spring-boot:run
curl -X POST localhost:8081/api/simulate-burst
```

سپس Grafana را در http://localhost:3000 باز کنید (پیش‌فرض `admin`/`admin`)، به **Explore → Loki** بروید و `{service="api-transmitter-demo"}` را بزنید.

ارسال دستی لاگ:

```bash
curl -X POST localhost:8080/v1/logs \
  -H 'Content-Type: application/json' -H 'Authorization: Bearer change-me' \
  -d '{"resourceLogs":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"my-svc"}}]},"scopeLogs":[{"logRecords":[{"severityText":"ERROR","body":{"stringValue":"boom"}}]}]}]}'
```

هر OpenTelemetry SDK یا Collector کار می‌کند: خروجی OTLP/HTTP لاگ را به `http://<host>:8080/v1/logs` (Protobuf یا JSON، gzip مجاز) وصل کنید و هدر `Authorization: Bearer <key>` را بگذارید.

## پیکربندی

همه تنظیمات در [`application.yml`](src/main/resources/application.yml) هستند و با متغیر محیطی override می‌شوند.

| متغیر | پیش‌فرض | کاربرد |
|---|---|---|
| `AIOPS_API_KEY` | *(خالی = بدون احراز هویت، فقط توسعه)* | کلید مشترک برای `/v1/**` و `/actuator/**` (health باز می‌ماند). با `Authorization: Bearer` یا `X-API-Key` |
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | `aiops_db` محلی | PostgreSQL |
| `KAFKA_BOOTSTRAP_SERVERS`، `AIOPS_KAFKA_ENABLED`، `AIOPS_KAFKA_TOPIC` | `localhost:9092`، `true`، `aiops.logs.raw` | ورودی Kafka |
| `AIOPS_LOKI_URL`، `AIOPS_LOKI_ENABLED` | `http://localhost:3100`، `true` | مقصد Loki |
| `AIOPS_LOKI_BATCH_SIZE`، `AIOPS_LOKI_FLUSH_INTERVAL_MS` | `100`، `1000` | ارسال دسته‌ای |
| `AIOPS_OTLP_MAX_BODY_BYTES` | `10485760` | سقف بدنه OTLP بعد از decompress |
| `AIOPS_DEBOUNCE_WINDOW_SECONDS`، `AIOPS_DEBOUNCE_MAX_SIZE` | `60`، `50000` | پنجره حذف خطای تکراری |
| `AIOPS_DETECTOR_HOST` / `_PORT` / `_ENABLED` / `_TIMEOUT_MS` | `localhost` / `50051` / `true` / `500` | detector لایه ۱. اگر خاموش یا کند باشد، فیلتر قواعد محلی جایگزین می‌شود |
| `AIOPS_ANALYSIS_WINDOW_SIZE`، `AIOPS_ANALYSIS_FLUSH_INTERVAL_MS` | `20`، `500` | تعداد رویداد در هر پنجره‌ی ارسالی به detector و حداکثر انتظار برای پنجره ناقص |
| `AIOPS_BUFFER_LINES_PER_SERVICE` | `500` | تعداد خطوط زمینه در حافظه برای هر سرویس |
| `AIOPS_LLM_BASE_URL`، `AIOPS_LLM_MODEL`، `AIOPS_LLM_NUM_CTX`، `AIOPS_LLM_ENABLED` | `http://localhost:11434`، `qwen2.5-coder:7b`، `8192`، `true` | LLM محلی (Ollama). تحلیل هر بار یک حادثه؛ خروجی انگلیسی و با JSON اجباری |

کدهای پاسخ OTLP: `400` بدنه خراب (تکرار نکنید)، `401` کلید نادرست، `413` بدنه بزرگ، `415` encoding پشتیبانی‌نشده، `503` همراه `Retry-After` خطای موقت (دوباره بفرستید).

متریک‌ها: `GET /actuator/prometheus` (با کلید)، از جمله `aiops.loki.dropped.events` به تفکیک دلیل.

## کیفیت ریشه‌یابی

مدل کوچک محلی اگر خطاهای بی‌ربط را ببیند آن‌ها را قاطی می‌کند؛ پس «آنچه به مدل می‌دهیم» از «کدام مدل» مهم‌تر است. ارکستریتور به همین دلیل:

۱. استک‌تریس خطای اصلی را فشرده می‌فرستد ([`StackTraceCompactor`](src/main/java/ir/mehdiyasinzadeh/aiops/rca/StackTraceCompactor.java)): همه‌ی هدرهای exception و همه‌ی `Caused by`ها، فریم‌های محل پرتاب و فریم‌های کد برنامه می‌مانند و فریم‌های فریم‌ورک/JDK به یک خط `... N framework frames omitted` تبدیل می‌شوند؛
۲. **حقایق کلیدی** استخراج‌شده از تریس را اضافه می‌کند (عمیق‌ترین exception، اولین فریم کد برنامه)؛
۳. خطاهای دیگر در خطوط اطراف را با یک نشانگر تک‌خطی مثل `[OTHER ERROR EVENT omitted: SQLException]` جایگزین می‌کند.

یک بنچمارک اختیاری رویدادهای واقعی را روی Ollama واقعی اجرا می‌کند و بررسی می‌کند هر پاسخ علت واقعی را بگوید و از خطاهای همسایه چیزی نیاورد:

```bash
AIOPS_RCA_BENCHMARK=true AIOPS_LLM_BASE_URL=http://<ollama-host>:11434 \
  AIOPS_RCA_BENCHMARK_LABEL=mytry ./mvnw test -Dtest=RcaBenchmark   # گزارش: target/rca-benchmark-mytry.md
```

نتیجه روی `qwen2.5-coder:7b` (GPU شش‌گیگ): نمره ۶ از ۸ ← ۸ از ۸ و زمان هر تحلیل ۶ تا ۱۱ ثانیه ← ۳ تا ۴ ثانیه. طراحی: [ADR 0006](docs/adr/0006-rca-input-hygiene.md).

## ساخت و تست

```bash
./mvnw test          # تست واحد و یکپارچه (H2، بدون Docker؛ بنچمارک LLM مگر با فعال‌سازی اجرا نمی‌شود)
./mvnw package       # jar اجرایی در target/
```
