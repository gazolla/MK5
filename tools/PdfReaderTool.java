///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS org.apache.pdfbox:pdfbox:3.0.2
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Extracts text from a PDF document (supports local paths and remote URLs).

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.Duration;

public class PdfReaderTool extends ToolPlugin {

    private static final int MAX_CHARS = 15_000;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    PdfReaderTool() { super("pdf-reader-tool", "capability.pdf.extract"); }

    public static void main(String[] args) throws Exception { new PdfReaderTool().start(); }

    @Override
    protected String execute(JsonNode input) throws Exception {
        JsonNode sourceNode = input.get("source");
        if (sourceNode == null || sourceNode.asText().isBlank())
            throw new IllegalArgumentException("missing required field 'source'");

        String source = sourceNode.asText().trim();
        String text   = source.startsWith("http://") || source.startsWith("https://")
                ? readFromUrl(source)
                : readFromFile(source);

        if (text == null || text.isBlank())
            return "PDF read successfully but no text could be extracted (may be image-based or scanned).";

        String content = text.length() > MAX_CHARS
                ? text.substring(0, MAX_CHARS) + "\n\n[content truncated to " + MAX_CHARS + " chars]"
                : text;
        return "Source: " + source + "\n--- PDF CONTENT ---\n\n" + content;
    }

    private static String readFromFile(String filePath) throws Exception {
        File file = new File(filePath);
        if (!file.exists() || !file.isFile())
            throw new IllegalArgumentException("File not found: " + filePath);
        try (PDDocument doc = Loader.loadPDF(file)) {
            if (doc.isEncrypted()) throw new IllegalArgumentException("Cannot read encrypted PDF.");
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        }
    }

    private static String readFromUrl(String url) throws Exception {
        Path tempDir  = Path.of(System.getProperty("java.io.tmpdir"));
        Path tempFile = Files.createTempFile(tempDir, "mk5-pdf-", ".pdf");
        try {
            HttpResponse<Path> response = HTTP.send(
                    HttpRequest.newBuilder().uri(URI.create(url))
                            .header("User-Agent", "MK5-PdfReaderTool/1.0")
                            .timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofFile(tempFile));
            if (response.statusCode() != 200)
                throw new RuntimeException("HTTP GET failed: " + response.statusCode());
            return readFromFile(tempFile.toAbsolutePath().toString());
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }
}
