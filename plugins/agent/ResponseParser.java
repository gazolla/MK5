// ResponseParser.java — included via //SOURCES in Agent.java (no JBang header needed)
// Extracts structured tags from LLM response text.

import dev.langchain4j.data.message.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

class ResponseParser {

    /** Extracts content between [TAG]...[/TAG] or [TAG]...end-of-string (trimmed). */
    static String extractTag(String text, String tag) {
        Pattern p = Pattern.compile("\\[" + tag + "\\](.*?)(?:\\[/" + tag + "\\]|\\[|$)", Pattern.DOTALL);
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    /** Extracts raw content between [TAG] and [/TAG], falling back to end-of-string. */
    static String extractTagRaw(String text, String tag) {
        int start = text.indexOf("[" + tag + "]") + tag.length() + 2;
        if (start < tag.length() + 2) return "{}";
        String after = text.substring(start).trim();
        int end = after.indexOf("[/" + tag + "]");
        return end >= 0 ? after.substring(0, end).trim() : after.trim();
    }

    /** Extracts the JSON object from an [ACTION]...} block. */
    static String extractActionJson(String text) {
        int start = text.indexOf("[ACTION]") + 8;
        int end   = text.lastIndexOf("}");
        return (start > 7 && end > start) ? text.substring(start, end + 1).trim() : "{}";
    }

    /**
     * Extracts the final answer from an [ANSWER]...[/ANSWER] block.
     * Falls back to the raw text with control tags stripped.
     */
    static String extractAnswer(String raw) {
        Pattern p = Pattern.compile("\\[ANSWER\\](.*?)\\[/ANSWER\\]", Pattern.DOTALL);
        Matcher m = p.matcher(raw);
        if (m.find()) return m.group(1).trim();
        return raw.replaceAll("(?s)\\[THOUGHT\\].*?\\[/THOUGHT\\]", "")
                  .replaceAll("(?s)\\[ACTION\\].*?$", "")
                  .replaceAll("(?s)\\[DELEGATE\\].*?$", "")
                  .replaceAll("\\[.*?\\]", "").trim();
    }

    /** Skips any leading non-JSON text (e.g. "format: ") before the opening brace. */
    static String trimToJson(String s) {
        int i = s.indexOf('{');
        return i > 0 ? s.substring(i) : s;
    }

    /** Returns the text content of an AiMessage or UserMessage. */
    static String getMessageText(ChatMessage msg) {
        if (msg instanceof AiMessage ai) return ai.text();
        if (msg instanceof UserMessage u)
            return u.contents().stream()
                    .filter(c -> c instanceof TextContent)
                    .map(c -> ((TextContent) c).text())
                    .collect(Collectors.joining("\n"));
        return "";
    }
}
