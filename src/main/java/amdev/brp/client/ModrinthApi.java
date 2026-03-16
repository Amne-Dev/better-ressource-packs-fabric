package amdev.brp.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ModrinthApi {
    private static final String API_BASE = "https://api.modrinth.com/v2";
    private static final String USER_AGENT = "better-ressource-packs/1.0.0";
    public static final int DEFAULT_SEARCH_LIMIT = 24;
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private ModrinthApi() {
    }

    public static List<ModrinthProject> searchResourcePacks(String query, String minecraftVersion)
        throws IOException, InterruptedException {
        return searchResourcePackPage(query, minecraftVersion, 0, DEFAULT_SEARCH_LIMIT).projects();
    }

    public static SearchPage searchResourcePackPage(String query, String minecraftVersion, int offset, int limit)
        throws IOException, InterruptedException {
        String normalizedQuery = query == null ? "" : query.trim();
        String facets = "[[\"project_type:resourcepack\"],[\"versions:" + minecraftVersion + "\"]]";
        String index = normalizedQuery.isEmpty() ? "downloads" : "relevance";
        String endpoint = API_BASE + "/search"
            + "?limit=" + Math.max(1, limit)
            + "&offset=" + Math.max(0, offset)
            + "&index=" + index
            + "&query=" + urlEncode(normalizedQuery)
            + "&facets=" + urlEncode(facets);
        JsonObject response = requestJsonObject(URI.create(endpoint));
        JsonArray hits = response.getAsJsonArray("hits");
        int totalHits = getAsInt(response, "total_hits");
        if (hits == null || hits.isEmpty()) {
            return new SearchPage(List.of(), totalHits, Math.max(0, offset), Math.max(1, limit));
        }

        List<ModrinthProject> projects = new ArrayList<>();
        for (JsonElement hitElement : hits) {
            if (!hitElement.isJsonObject()) {
                continue;
            }

            JsonObject hit = hitElement.getAsJsonObject();
            String projectId = getAsString(hit, "project_id");
            if (projectId.isEmpty()) {
                continue;
            }

            String title = getAsString(hit, "title");
            if (title.isEmpty()) {
                title = getAsString(hit, "slug");
            }
            String description = getAsString(hit, "description");
            String iconUrl = getAsString(hit, "icon_url");
            projects.add(new ModrinthProject(projectId, title, description, iconUrl));
        }

        return new SearchPage(List.copyOf(projects), totalHits, Math.max(0, offset), Math.max(1, limit));
    }

    public static Path downloadLatestPack(ModrinthProject project, String minecraftVersion, Path resourcePackDirectory)
        throws IOException, InterruptedException {
        ModrinthFile file = resolveLatestPackFile(project.projectId(), minecraftVersion);
        Files.createDirectories(resourcePackDirectory);
        String filename = sanitizeFilename(file.filename());
        Path target = resolveUniquePath(resourcePackDirectory, filename);
        downloadFile(file.url(), target);
        return target;
    }

    public static boolean hasCompatiblePackAlreadyPresent(ModrinthProject project, String minecraftVersion, Path resourcePackDirectory)
        throws IOException, InterruptedException {
        if (project == null) {
            return false;
        }
        return hasCompatiblePackAlreadyPresent(project.projectId(), minecraftVersion, resourcePackDirectory);
    }

    public static boolean hasCompatiblePackAlreadyPresent(String projectId, String minecraftVersion, Path resourcePackDirectory)
        throws IOException, InterruptedException {
        if (projectId == null || projectId.isBlank() || resourcePackDirectory == null || !Files.isDirectory(resourcePackDirectory)) {
            return false;
        }

        Set<String> candidateFilenames = resolveCompatibleFilenames(projectId, minecraftVersion);
        if (candidateFilenames.isEmpty()) {
            return false;
        }

        for (String filename : candidateFilenames) {
            if (filename.isBlank()) {
                continue;
            }
            if (containsPackFilename(resourcePackDirectory, filename)) {
                return true;
            }
        }
        return false;
    }

    private static ModrinthFile resolveLatestPackFile(String projectId, String minecraftVersion)
        throws IOException, InterruptedException {
        JsonArray versions = requestCompatibleVersions(projectId, minecraftVersion);
        if (versions.isEmpty()) {
            throw new IOException("No compatible versions found on Modrinth.");
        }

        for (JsonElement versionElement : versions) {
            if (!versionElement.isJsonObject()) {
                continue;
            }

            JsonObject version = versionElement.getAsJsonObject();
            JsonArray files = version.getAsJsonArray("files");
            if (files == null || files.isEmpty()) {
                continue;
            }

            JsonObject selected = null;
            for (JsonElement fileElement : files) {
                if (!fileElement.isJsonObject()) {
                    continue;
                }
                JsonObject candidate = fileElement.getAsJsonObject();
                if (selected == null) {
                    selected = candidate;
                }
                if (candidate.has("primary") && candidate.get("primary").isJsonPrimitive()
                    && candidate.getAsJsonPrimitive("primary").getAsBoolean()) {
                    selected = candidate;
                    break;
                }
            }

            if (selected == null) {
                continue;
            }

            String url = getAsString(selected, "url");
            String filename = getAsString(selected, "filename");
            if (!url.isEmpty() && !filename.isEmpty()) {
                return new ModrinthFile(url, filename);
            }
        }

        throw new IOException("No downloadable files were found for this project.");
    }

    private static Set<String> resolveCompatibleFilenames(String projectId, String minecraftVersion)
        throws IOException, InterruptedException {
        JsonArray versions = requestCompatibleVersions(projectId, minecraftVersion);
        Set<String> filenames = new HashSet<>();
        for (JsonElement versionElement : versions) {
            if (!versionElement.isJsonObject()) {
                continue;
            }

            JsonArray files = versionElement.getAsJsonObject().getAsJsonArray("files");
            if (files == null || files.isEmpty()) {
                continue;
            }

            for (JsonElement fileElement : files) {
                if (!fileElement.isJsonObject()) {
                    continue;
                }
                String filename = sanitizeFilename(getAsString(fileElement.getAsJsonObject(), "filename"));
                if (!filename.isBlank()) {
                    filenames.add(filename);
                }
            }
        }
        return filenames;
    }

    private static JsonArray requestCompatibleVersions(String projectId, String minecraftVersion)
        throws IOException, InterruptedException {
        String endpoint = API_BASE + "/project/" + projectId + "/version"
            + "?game_versions=" + urlEncode("[\"" + minecraftVersion + "\"]");
        JsonArray versions = requestJsonArray(URI.create(endpoint));
        if (versions.isEmpty()) {
            return new JsonArray();
        }
        return versions;
    }

    private static boolean containsPackFilename(Path resourcePackDirectory, String filename) throws IOException {
        Path exact = resourcePackDirectory.resolve(filename);
        if (Files.isRegularFile(exact)) {
            return true;
        }

        int dotIndex = filename.lastIndexOf('.');
        String baseName = dotIndex >= 0 ? filename.substring(0, dotIndex) : filename;
        String extension = dotIndex >= 0 ? filename.substring(dotIndex) : "";
        String prefix = baseName + "-";

        try (var paths = Files.list(resourcePackDirectory)) {
            return paths
                .filter(Files::isRegularFile)
                .map(path -> path.getFileName().toString())
                .anyMatch(existingName -> matchesSuffixedFilename(existingName, filename, prefix, extension));
        }
    }

    private static boolean matchesSuffixedFilename(String existingName, String exactName, String prefix, String extension) {
        if (existingName.equals(exactName)) {
            return true;
        }
        if (!existingName.startsWith(prefix) || !existingName.endsWith(extension)) {
            return false;
        }

        int suffixEnd = existingName.length() - extension.length();
        String suffix = existingName.substring(prefix.length(), suffixEnd);
        if (suffix.isEmpty()) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static void downloadFile(String url, Path target) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .header("User-Agent", USER_AGENT)
            .GET()
            .timeout(Duration.ofMinutes(2))
            .build();

        HttpResponse<InputStream> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        int statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
            throw new IOException("Failed to download file (HTTP " + statusCode + ").");
        }

        try (InputStream body = response.body()) {
            Files.copy(body, target);
        }
    }

    private static JsonObject requestJsonObject(URI uri) throws IOException, InterruptedException {
        JsonElement element = requestJsonElement(uri);
        if (!element.isJsonObject()) {
            throw new IOException("Unexpected Modrinth API response type.");
        }
        return element.getAsJsonObject();
    }

    private static JsonArray requestJsonArray(URI uri) throws IOException, InterruptedException {
        JsonElement element = requestJsonElement(uri);
        if (!element.isJsonArray()) {
            throw new IOException("Unexpected Modrinth API response type.");
        }
        return element.getAsJsonArray();
    }

    private static JsonElement requestJsonElement(URI uri) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .GET()
            .timeout(Duration.ofSeconds(20))
            .build();

        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
            throw new IOException("Modrinth API request failed (HTTP " + statusCode + ").");
        }
        return JsonParser.parseString(response.body());
    }

    private static String getAsString(JsonObject object, String key) {
        if (!object.has(key) || object.get(key).isJsonNull()) {
            return "";
        }
        return object.getAsJsonPrimitive(key).getAsString();
    }

    private static int getAsInt(JsonObject object, String key) {
        if (!object.has(key) || object.get(key).isJsonNull()) {
            return 0;
        }
        return object.getAsJsonPrimitive(key).getAsInt();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String sanitizeFilename(String filename) {
        String sanitized = filename.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (sanitized.isEmpty()) {
            return "modrinth-resource-pack.zip";
        }
        return sanitized;
    }

    private static Path resolveUniquePath(Path dir, String filename) {
        Path candidate = dir.resolve(filename);
        if (!Files.exists(candidate)) {
            return candidate;
        }

        int dotIndex = filename.lastIndexOf('.');
        String baseName = dotIndex >= 0 ? filename.substring(0, dotIndex) : filename;
        String extension = dotIndex >= 0 ? filename.substring(dotIndex) : "";
        int suffix = 1;
        while (true) {
            Path suffixed = dir.resolve(baseName + "-" + suffix + extension);
            if (!Files.exists(suffixed)) {
                return suffixed;
            }
            suffix++;
        }
    }

    public record ModrinthProject(String projectId, String title, String description, String iconUrl) {
    }

    public record SearchPage(List<ModrinthProject> projects, int totalHits, int offset, int limit) {
    }

    private record ModrinthFile(String url, String filename) {
    }
}
