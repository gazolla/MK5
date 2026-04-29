///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Date/time utilities: current time, format, convert timezone, diff, add durations.

import com.fasterxml.jackson.databind.JsonNode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

public class DateTimeTool extends ToolPlugin {

    DateTimeTool() { super("datetime-tool", "capability.datetime.query"); }

    public static void main(String[] args) throws Exception { new DateTimeTool().start(); }

    @Override
    protected String execute(JsonNode input) throws Exception {
        String op = text(input, "op", "now").toLowerCase();
        return switch (op) {
            case "now"     -> now(text(input, "zone", null), text(input, "format", null));
            case "convert" -> convert(text(input, "time", ""), text(input, "from", "UTC"), text(input, "to", "UTC"));
            case "diff"    -> diff(text(input, "a", ""), text(input, "b", ""), text(input, "unit", "seconds"));
            case "add"     -> add(text(input, "time", ""), input.get("amount") != null ? input.get("amount").asLong() : 0L, text(input, "unit", "seconds"));
            default -> throw new IllegalArgumentException("Unknown op: " + op);
        };
    }

    private static String now(String zone, String format) {
        ZoneId       z = zone == null ? ZoneId.systemDefault() : ZoneId.of(zone);
        ZonedDateTime t = ZonedDateTime.now(z);
        if (format != null && !format.isBlank())
            return t.format(DateTimeFormatter.ofPattern(format, Locale.ROOT));
        return t.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                + " (" + z.getId() + ", weekday=" + t.getDayOfWeek() + ")";
    }

    private static String convert(String time, String from, String to) {
        ZonedDateTime src = LocalDateTime.parse(time).atZone(ZoneId.of(from));
        return src.withZoneSameInstant(ZoneId.of(to)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static String diff(String a, String b, String unit) {
        return String.valueOf(chronoUnit(unit).between(Instant.parse(a), Instant.parse(b)));
    }

    private static String add(String time, long amount, String unit) {
        return Instant.parse(time).plus(amount, chronoUnit(unit)).toString();
    }

    private static ChronoUnit chronoUnit(String unit) {
        return switch (unit.toLowerCase()) {
            case "seconds", "secs" -> ChronoUnit.SECONDS;
            case "minutes", "mins" -> ChronoUnit.MINUTES;
            case "hours"           -> ChronoUnit.HOURS;
            case "days"            -> ChronoUnit.DAYS;
            default -> throw new IllegalArgumentException("Unit must be seconds|minutes|hours|days");
        };
    }

    private static String text(JsonNode n, String field, String def) {
        JsonNode v = n.get(field);
        return (v == null || v.isNull()) ? def : v.asText();
    }
}
