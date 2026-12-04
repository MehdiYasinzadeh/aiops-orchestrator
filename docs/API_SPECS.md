# سند مشخصات قراردادهای واسط و پروتکل‌های ارتباطی (API & Protocol Specifications)

## نام محصول: پلتفرم هوشمند تحلیل و ریشه‌یابی رخدادها در سیستم‌های توزیع‌شده (Enterprise AIOps Platform)
* **نسخه سند:** 1.1.0 (به‌روزرسانی ۲۰۲۶-۱۲-۰۴؛ بخش ۴ اکنون پروتکل پیاده‌شده را شرح می‌دهد)
* **وضعیت:** پیش‌نویس جهت بررسی (Draft for Review)
* **پروتکل پایه ارتباطات بین‌سرویسی:** **gRPC بر بستر HTTP/2 با سریالایزیشن Protocol Buffers (Protobuf)**
* **معمار سیستم:** مهدی یاسین‌زاده

---

## ۱. معماری ارتباطات مبتنی بر gRPC (Inter-Service Communication Architecture)

تمامی ارتباطات داخلی میان مؤلفه‌های پلتفرم (`aiops-orchestrator`, `aiops-laya-detector` و سرویس‌های ورودی) بر پایه **پروتکل ارتباطی gRPC و باینری Protobuf** انجام می‌شود:

### مزایای کلیدی gRPC در سیستم پایش لاگ:
1. **سرعت و تاخیر ناچیز (Sub-Millisecond Overhead):** سریالایزیشن باینری تا ۱۰ برابر سریع‌تر و فشرده‌تر از متون حجیم JSON است.
2. **پشتیبانی از استریمینگ دوطرفه (Bidirectional & Server/Client Streaming):** انتقال پیوسته استریم لاگ‌ها بدون نیاز به باز و بسته کردن مداوم سوکت‌های TCP.
3. **انطباق نوع داده قوی (Strict Type-Safety):** کدهای کلاینت جاوا (در اسپرینگ‌بوت) و سرور پایتون از روی یک فایل مرجع واحد `.proto` تولید می‌شوند.

```
+-------------------------------------------------------------------------------------------------+
|                                 Inter-Service gRPC Flow Architecture                            |
|                                                                                                 |
|   [Target Application / Shippers]                                                               |
|                 │                                                                               |
|                 ▼ (OTLP HTTP /v1/logs  &  Kafka Topic: aiops.logs.raw)                          |
|   ┌─────────────────────────────┐                                                               |
|   │     aiops-orchestrator      │ <==== (gRPC AnomalyDetectorService) ====> [aiops-laya-detector] |
|   │  (Spring Boot 4.2 / Java 25)│                                           [ (Python gRPC Srv) ]
|   └─────────────┬───────────────┘                                                               |
|                 │                                                                               |
|                 ▼ (Local REST API / Strict JSON Protocol)                                       |
|   ┌─────────────────────────────┐                                                               |
|   │      Local LLM Runtime      │                                                               |
|   └─────────────────────────────┘                                                               |
+-------------------------------------------------------------------------------------------------+
```

---

## ۲. قرارداد سرویس تشخیص سریع ناهنجاری (`detector.proto`)

این فایل پروتوباف (`.proto`) قرارداد رسمی ارتباط بین هسته **Spring Boot** و سرویس پایتونی **Laya** است:

```protobuf
syntax = "proto3";

package aiops.detector.v1;

option java_multiple_files = true;
option java_package = "ir.mehdiyasinzadeh.aiops.grpc.detector";
option java_outer_classname = "DetectorProto";

// سرویس تشخیص ناهنجاری لایه اول
service AnomalyDetectorService {
  // ارزیابی یک پنجره لاگ به صورت تک‌فراخوانی (Unary)
  rpc ClassifyWindow (ClassifyWindowRequest) returns (ClassifyWindowResponse);

  // ارزیابی جریانی و بدون وقفه پنجره‌های لاگ (Client Streaming)
  rpc StreamClassifyWindows (stream ClassifyWindowRequest) returns (stream ClassifyWindowResponse);
}

// پیام درخواست ارزیابی پنجره لاگ
message ClassifyWindowRequest {
  string window_id = 1;
  string service_name = 2;
  repeated string log_lines = 3;
  int64 start_line = 4;
  int64 end_line = 5;
  int64 timestamp_epoch_ms = 6;
}

// وضعیت خروجی طبقه‌بندی
enum ClassificationLabel {
  LABEL_UNSPECIFIED = 0;
  NORMAL = 1;
  ERROR = 2;
}

// پیام پاسخ ارزیابی
message ClassifyWindowResponse {
  string window_id = 1;
  ClassificationLabel label = 2;
  float confidence = 3;
  string rule_triggered = 4;
  int64 evaluation_duration_micros = 5;
}
```

---

## ۳. قرارداد دریافت لاگ‌ها از سرویس‌های اسپرینگ (OTLP /v1/logs & Kafka)

دریافت لاگ‌ها از سرویس‌های مبدا بر پایه استراتژی Zero-Intrusion از طریق دو کانال استاندارد انجام می‌شود:
1. **پروتکل استاندارد OTLP/HTTP (`POST /v1/logs`):**
   * پشتیبانی از فرمت پیش‌فرض باینری `application/x-protobuf` (استاندارد `ExportLogsServiceRequest` در OpenTelemetry Java Agent و Spring Boot OTLP) و فرمت `application/json`.
   * نگاشت خودکار `service.name`، `deployment.environment`، `severityText`، `thread.name` و `exception.stacktrace` به مدل داخلی پلتفرم.
2. **کانال Kafka (تاپیک `aiops.logs.raw`):**
   * مصرف ناهمگام پیام‌های لاگ با پشتیبانی از ساختار JSON استاندارد و fallback خودکار برای متون ساده.

---

## ۴. پروتکل تعامل هوشمند چندمرحله‌ای با مدل استنتاج (مطابق پیاده‌سازی)

ارکستریتور از طریق Spring AI (`ChatClient`) با Ollama (`/api/chat`) صحبت می‌کند و پاسخ با خروجی ساختاریافته‌ی Ollama (`format` = JSON schema) مقید می‌شود. حلقه، محدودیت‌ها و آوردن خطوط را کد ما انجام می‌دهد (`RootCauseAnalysisService`)، نه tool-calling خودِ مدل.

### ۴.۱. دستورالعمل سیستم (خلاصه)
مدل یک SRE است که **یک** رخداد خطا را همراه خطوط اطرافش می‌گیرد. قواعد: پاسخ انگلیسی؛ فقط شیء JSON؛ استک‌تریس رخداد اصلی شاهد اصلی است (آخرین «Caused by» معمولاً علت واقعی است)؛ خطاهای دیگر در خطوط اطراف با `[OTHER ERROR EVENT ...]` علامت خورده‌اند و نباید ذکر یا قاطی شوند؛ بدون ساختن واقعیت؛ `root_cause` حداکثر ۳ جمله؛ `remediation` بین ۲ تا ۵ گام مشخص و شماره‌دار درباره‌ی همان رخداد. منبع: `RcaPrompts.SYSTEM`.

### ۴.۲. پیام کاربر در نوبت اول
```text
Service: {service_name}
Error signature: {RootException@Class.method}

FAILING EVENT
[ERROR] [{thread}] {logger} - {message}
{استک‌تریس فشرده: همه‌ی هدرها و «Caused by»ها، فریم‌های محل پرتاب و کد برنامه،
 "... N framework frames omitted"}

KEY FACTS (extracted from the stack trace)
- Deepest exception: {آخرین «Caused by» یا اولین خط exception}
- First application frame: {class.method(File.java:line)}

LOG LINES BEFORE THE ERROR (oldest first):   (تا ۳۰ خط، هر کدام حداکثر ۵۰۰ نویسه)
{خطوط ساده؛ خطاهای دیگر به شکل "[OTHER ERROR EVENT omitted, unrelated to the failing event: SQLException]"}

LOG LINES AFTER THE ERROR:                   (تا ۱۰ خط)
{...}
```
محدودیت‌ها: پیام ۱۵۰۰ نویسه و تریس فشرده ۴۰۰۰ نویسه. اگر تریس بلندتر باشد تعداد فریم‌های برنامه در هر بلوک کم می‌شود (۱۵، ۸، ۴، ۲) ولی همه‌ی هدرهای exception می‌مانند.

### ۴.۳. اسکیمای پاسخ (تخت، با اجبار Ollama)
```json
{
  "status": "DIAGNOSED",                 // یا "NEED_MORE_LOGS"
  "root_cause": "حداکثر ۳ جمله",
  "remediation": "1. ... 2. ...",
  "more_logs_direction": "BEFORE",       // BEFORE | AFTER | BOTH، فقط برای NEED_MORE_LOGS
  "more_logs_count": 20,                 // 1..50
  "more_logs_reason": "چه شاهدی کم است"
}
```
الزامی‌ها: `status`، `root_cause`، `remediation` (در `NEED_MORE_LOGS` رشته‌ی خالی). شدت (severity) جزو پاسخ نیست؛ شدت حادثه فعلاً مقدار ثابت پیش‌فرض است.

### ۴.۴. نوبت‌های دوم و سوم (خطوط تکمیلی)
```text
Here are the additional log lines you requested.

ADDITIONAL LINES BEFORE (older, oldest first): ...
ADDITIONAL LINES AFTER (newer): ...
Reply with the JSON object again.
```

### ۴.۵. محدودیت‌ها و پایداری

| تنظیم | پیش‌فرض | معنا |
|---|---|---|
| `aiops.llm.max-turns` | 3 | به نوبت آخر گفته می‌شود پایانی است و باید `DIAGNOSED` بدهد |
| `aiops.llm.context-before` / `context-after` | 30 / 10 | خطوط نوبت اول |
| `aiops.llm.per-request-max-lines` | 50 | سقف هر `NEED_MORE_LOGS` |
| `aiops.llm.max-extra-lines` | 150 | سقف مجموع درخواست‌های اضافه |
| `aiops.llm.queue-capacity` | 50 | حوادث در انتظار؛ مازاد کنار گذاشته و با تکرار خطا دوباره تلاش می‌شود |

پاسخ ناخوانا یک بار درخواست اصلاح می‌گیرد؛ code fence و بلوک `<think>` حذف می‌شوند. اگر باز هم شکست بخورد یا مدل مدام لاگ بیشتر بخواهد، حادثه با عبارت «Analysis inconclusive» و ارجاع به بررسی دستی ثبت می‌شود.
