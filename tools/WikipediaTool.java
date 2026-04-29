///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Fetches a clean summary from Wikipedia for a given topic.

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

public class WikipediaTool extends ToolPlugin {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    WikipediaTool() { super("wikipedia-tool", "capability.wikipedia.lookup"); }

    public static void main(String[] args) throws Exception { new WikipediaTool().start(); }

    @Override
    protected String execute(JsonNode input) throws Exception {
        JsonNode queryNode = input.get("query");
        if (queryNode == null || queryNode.asText().isBlank())
            throw new IllegalArgumentException("missing required field 'query'");

        String query = queryNode.asText().trim();
        String url   = "https://en.wikipedia.org/w/api.php"
                + "?action=query&prop=extracts&exintro=true&explaintext=true"
                + "&generator=search&gsrsearch=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&gsrlimit=1&format=json";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "MK5-WikipediaTool/1.0 (https://github.com/MK5)")
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(15))
                .GET().build();

        HttpResponse<String> resp = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new RuntimeException("HTTP " + resp.statusCode() + " - " + resp.body());

        JsonNode pages = Event.MAPPER.readTree(resp.body()).path("query").path("pages");
        if (pages.isMissingNode() || pages.isEmpty())
            return "No Wikipedia entry found for: " + query;

        JsonNode page    = pages.elements().next();
        String   title   = page.path("title").asText("");
        String   extract = page.path("extract").asText("");

        if (extract.isBlank())
            return "Wikipedia page found ('" + title + "') but no summary was available.";

        return "URL: https://en.wikipedia.org/wiki/"
                + URLEncoder.encode(title.replace(" ", "_"), StandardCharsets.UTF_8)
                + "\nTitle: " + title + "\n\nSummary:\n" + extract;
    }
}
