[CoderSkill: Dependency Catalog]

## ALWAYS PRESENT — include in every tool, no exceptions

```
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
```

`jackson-databind` provides `JsonNode`, `ObjectNode`, `ObjectMapper`.
`jackson-datatype-jsr310` handles `LocalDate`, `LocalDateTime`, `Instant`, `ZonedDateTime` — required whenever any date/time type appears in input or output, even indirectly through the framework.

---

## HTTP calls — no extra dep needed

Java 21 `java.net.http.HttpClient` is sufficient for all REST/JSON calls.
Never add OkHttp, Apache HttpClient, or Feign for simple GET/POST.

---

## Additional deps — add ONLY when the task explicitly requires it

Consult this table. If the library you need is NOT listed, prefer the standard library.
Do NOT invent GAV coordinates — wrong group/artifact/version causes silent compile failure.

### HTML parsing / web scraping
```
//DEPS org.jsoup:jsoup:1.18.3
```
Use for: parsing HTML pages, extracting elements by CSS selector.
Do NOT use for plain JSON APIs — `HttpClient` + Jackson is enough.

### PDF reading
```
//DEPS org.apache.pdfbox:pdfbox:3.0.2
```
Use for: extracting text from PDF files or URLs.

### CSV parsing
```
//DEPS com.opencsv:opencsv:5.9
```
Use for: reading `.csv` files with headers.

### Excel / XLSX
```
//DEPS org.apache.poi:poi-ooxml:5.3.0
```
Use for: reading or writing `.xlsx` spreadsheets.

### QR code generation
```
//DEPS com.google.zxing:core:3.5.3
//DEPS com.google.zxing:javase:3.5.3
```

### Chart / image rendering
```
//DEPS org.knowm.xchart:xchart:3.8.8
```
Use for: generating bar, line, pie charts as PNG files.

### JWT (JSON Web Token)
```
//DEPS io.jsonwebtoken:jjwt-api:0.12.6
//DEPS io.jsonwebtoken:jjwt-impl:0.12.6
//DEPS io.jsonwebtoken:jjwt-jackson:0.12.6
```

### Template rendering (HTML/email)
```
//DEPS com.github.spullara.mustache.java:compiler:0.9.14
```

---

## What NEVER to add

| Library | Why not |
|---|---|
| `org.json:json` | We use Jackson — mixing ORGs causes classpath conflicts |
| `com.google.code.gson:gson` | Same — Jackson is already present |
| `org.springframework.*` | Way too heavy for a single-purpose JBang tool |
| `io.vertx.*` | Framework conflict with MK5 socket model |
| Any `*-SNAPSHOT` version | Unstable, not in Maven Central |

---

## Resolving an unknown dependency

If the task requires a library not listed above:
1. Use the standard Java library first (`java.net.http`, `java.util`, `java.time`).
2. If a third-party lib is truly needed, use only well-known GAV coordinates from Maven Central.
3. Prefer the latest stable minor of a well-known artifact over an obscure alternative.
