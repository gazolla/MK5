///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Fetches any webpage and returns clean, LLM-friendly text (title + body, truncated to ~12k chars).

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class BrowserTool extends ToolPlugin {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final int MAX_CHARS = 12_000;

    BrowserTool() { super("browser-tool", "capability.browser.fetch"); }

    public static void main(String[] args) throws Exception { new BrowserTool().start(); }

    @Override
    protected String execute(JsonNode input) throws Exception {
        JsonNode urlNode = input.get("url");
        if (urlNode == null || urlNode.asText().isBlank())
            throw new IllegalArgumentException("missing required field 'url'");

        String url = urlNode.asText().trim();
        if (isBlockedHost(url))
            throw new SecurityException("blocked host (private/loopback): " + url);
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            url = "https://" + url;

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "MK5-BrowserTool/1.0")
                .header("Accept", "text/html,application/xhtml+xml")
                .timeout(Duration.ofSeconds(20))
                .GET().build();

        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new RuntimeException("HTTP " + resp.statusCode());

        String html  = resp.body();
        String title = extractTitle(html);
        String text  = extractText(html);

        var sb = new StringBuilder();
        sb.append("URL: ").append(url).append("\n");
        if (!title.isBlank()) sb.append("Title: ").append(title).append("\n\n");
        sb.append("Content:\n").append(text);

        String result = sb.toString();
        return result.length() > MAX_CHARS
                ? result.substring(0, MAX_CHARS) + "\n\n[content truncated]"
                : result;
    }

    private static String extractTitle(String html) {
        int s = html.toLowerCase().indexOf("<title>");
        if (s < 0) return "";
        int e = html.toLowerCase().indexOf("</title>", s + 7);
        if (e < 0) return "";
        return clean(html.substring(s + 7, e));
    }

    private static String extractText(String html) {
        return clean(html
                .replaceAll("(?s)<script[^>]*>.*?</script>", " ")
                .replaceAll("(?s)<style[^>]*>.*?</style>", " ")
                .replaceAll("<[^>]+>", " ")
                .replaceAll("\\s+", " ").trim());
    }

    private static String clean(String s) {
        return s.replace("&nbsp;", " ").replace("&amp;", "&")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").trim();
    }

    private static boolean isBlockedHost(String url) {
        String host = url.toLowerCase().replaceFirst("^https?://", "");
        int slash = host.indexOf('/'); if (slash >= 0) host = host.substring(0, slash);
        int colon = host.indexOf(':'); if (colon >= 0) host = host.substring(0, colon);
        return host.equals("localhost") || host.equals("0.0.0.0")
                || host.startsWith("127.") || host.startsWith("10.")
                || host.startsWith("192.168.") || host.equals("169.254.169.254")
                || (host.startsWith("172.") && isPrivate172(host));
    }

    private static boolean isPrivate172(String host) {
        try { int n = Integer.parseInt(host.split("\\.")[1]); return n >= 16 && n <= 31; }
        catch (Exception e) { return false; }
    }
}
