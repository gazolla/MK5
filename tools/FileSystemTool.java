///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Safe sandboxed file system operations inside MK5 root. Input via JSON event payload.

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;

/**
 * FileSystemTool — sandboxed FS operations.
 * All paths are restricted to the MK5 project root; ".." traversal is rejected.
 *
 * Operations: ls, read, write, append, mkdir, delete, copy, move, info, exists
 */
public class FileSystemTool extends ToolPlugin {

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final long MAX_WRITE_BYTES = 5 * 1024 * 1024;
    private static final int  MAX_READ_CHARS  = 15_000;

    // tools/ is one level below MK5 root — ".." resolves to project root
    private static final Path SANDBOX_ROOT =
            Paths.get("..").toAbsolutePath().normalize();

    FileSystemTool() { super("filesystem-tool", "capability.filesystem.op"); }

    public static void main(String[] args) throws Exception { new FileSystemTool().start(); }

    @Override
    protected String execute(JsonNode req) throws Exception {
        String op = text(req, "op").toLowerCase();
        Files.createDirectories(SANDBOX_ROOT);
        return switch (op) {
            case "ls", "list" -> listDirectory(safePath(text(req, "path")));
            case "read"       -> readFile(safePath(text(req, "path")));
            case "write"      -> writeFile(safePath(text(req, "path")), text(req, "content"), false);
            case "append"     -> writeFile(safePath(text(req, "path")), text(req, "content"), true);
            case "mkdir"      -> { Files.createDirectories(safePath(text(req, "path"))); yield "Directory created"; }
            case "delete","rm"-> delete(safePath(text(req, "path")));
            case "copy"       -> copy(safePath(text(req, "path")), safePath(text(req, "target")));
            case "move","mv"  -> move(safePath(text(req, "path")), safePath(text(req, "target")));
            case "info","stat"-> fileInfo(safePath(text(req, "path")));
            case "exists"     -> String.valueOf(Files.exists(safePath(text(req, "path"))));
            default -> throw new IllegalArgumentException("Unknown operation: " + op);
        };
    }

    private Path safePath(String userPath) {
        if (userPath == null || userPath.isBlank())
            throw new IllegalArgumentException("Missing 'path'");
        Path resolved = SANDBOX_ROOT.resolve(userPath).normalize();
        if (!resolved.startsWith(SANDBOX_ROOT))
            throw new SecurityException("Path escapes sandbox: " + userPath);
        return resolved;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null ? "" : v.asText();
    }

    private static String listDirectory(Path path) throws IOException {
        if (!Files.exists(path))      throw new IOException("Not found: " + rel(path));
        if (!Files.isDirectory(path)) throw new IOException("Not a directory: " + rel(path));
        try (var stream = Files.list(path)) {
            return stream.map(p -> {
                String type = Files.isDirectory(p) ? "[DIR] " : "[FILE]";
                try { return String.format("%-6s %-10s %s", type, fmtSize(Files.isDirectory(p) ? 0 : Files.size(p)), p.getFileName()); }
                catch (Exception e) { return type + " " + p.getFileName(); }
            }).sorted().collect(Collectors.joining("\n"));
        }
    }

    private static String readFile(Path path) throws IOException {
        if (!Files.exists(path))     throw new IOException("File not found: " + rel(path));
        if (Files.isDirectory(path)) throw new IOException("Is a directory: " + rel(path));
        String content = Files.readString(path);
        return content.length() > MAX_READ_CHARS
                ? content.substring(0, MAX_READ_CHARS) + "\n\n... [truncated]" : content;
    }

    private static String writeFile(Path path, String content, boolean append) throws IOException {
        if (content == null) content = "";
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_WRITE_BYTES)
            throw new IOException("Content exceeds max size");
        Path parent = path.getParent();
        if (parent != null) Files.createDirectories(parent);
        StandardOpenOption[] opts = append
                ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                : new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING};
        Files.writeString(path, content, opts);
        return (append ? "Appended to " : "Wrote ") + rel(path);
    }

    private static String delete(Path path) throws IOException {
        if (!Files.exists(path)) throw new IOException("Not found: " + rel(path));
        Files.deleteIfExists(path);
        return "Deleted: " + rel(path);
    }

    private static String copy(Path src, Path dst) throws IOException {
        Path parent = dst.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
        return "Copied " + rel(src) + " -> " + rel(dst);
    }

    private static String move(Path src, Path dst) throws IOException {
        Path parent = dst.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        return "Moved " + rel(src) + " -> " + rel(dst);
    }

    private static String fileInfo(Path path) throws IOException {
        if (!Files.exists(path)) throw new IOException("Not found: " + rel(path));
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class);
        return String.join("\n",
                "Path     : " + rel(path),
                "Type     : " + (Files.isDirectory(path) ? "Directory" : "File"),
                "Size     : " + fmtSize(a.size()),
                "Created  : " + DATE_FMT.format(a.creationTime().toInstant()),
                "Modified : " + DATE_FMT.format(a.lastModifiedTime().toInstant()));
    }

    private static String rel(Path p)      { return SANDBOX_ROOT.relativize(p).toString(); }
    private static String fmtSize(long b)  {
        if (b < 1024)        return b + " B";
        if (b < 1024 * 1024) return String.format("%.1f KB", b / 1024.0);
        return String.format("%.1f MB", b / (1024.0 * 1024.0));
    }
}
