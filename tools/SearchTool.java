///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Web search via Brave Search API. Returns top results with title, URL, and snippet.

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

public class SearchTool extends ToolPlugin {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    SearchTool() { super("search-tool", "capability.search.query"); }

    public static void main(String[] args) throws Exception { new SearchTool().start(); }

    @Override
    protected String execute(JsonNode input) throws Exception {
        JsonNode queryNode = input.get("query");
        if (queryNode == null || queryNode.asText().isBlank())
            throw new IllegalArgumentException("missing required field 'query'");

        String query  = queryNode.asText().trim();
        String apiKey = System.getenv("BRAVE_API_KEY");
        if (apiKey == null || apiKey.isBlank())
            throw new IllegalStateException("BRAVE_API_KEY env var not set");

        String url = "https://api.search.brave.com/res/v1/web/search?q="
                + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&count=5";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .header("X-Subscription-Token", apiKey)
                .timeout(Duration.ofSeconds(15))
                .GET().build();

        HttpResponse<String> resp = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new RuntimeException("HTTP " + resp.statusCode() + " - " + resp.body());

        JsonNode results = Event.MAPPER.readTree(resp.body()).path("web").path("results");
        if (results.isMissingNode() || results.isEmpty()) return "No results found.";

        var sb = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            JsonNode item = results.get(i);
            sb.append(i + 1).append(". ").append(item.path("title").asText()).append("\n")
              .append("   ").append(item.path("url").asText()).append("\n")
              .append("   ").append(item.path("description").asText()).append("\n\n");
        }
        return sb.toString().trim();
    }
}
