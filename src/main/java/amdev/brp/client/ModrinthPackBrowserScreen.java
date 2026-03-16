package amdev.brp.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;

import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

public final class ModrinthPackBrowserScreen extends Screen {
    private static final int SEARCH_ROW_Y = 28;
    private static final int SEARCH_HEIGHT = 20;
    private static final int SEARCH_BUTTON_WIDTH = 92;
    private static final int LIST_TOP = 56;
    private static final int LIST_BOTTOM_MARGIN = 52;
    private static final int LIST_ENTRY_HEIGHT = 52;
    private static final int ICON_SIZE = 32;
    private static final int STATUS_Y_MARGIN = 42;
    private static final int PAGE_SIZE = ModrinthApi.DEFAULT_SEARCH_LIMIT;
    private static final double LOAD_MORE_SCROLL_THRESHOLD = 24.0D;
    private static final long ENTRY_DOUBLE_CLICK_WINDOW_MS = 350L;
    private static final String DOWNLOADED_PROJECTS_CACHE_FILE = ".better-ressource-packs-downloaded-projects.txt";
    private static final String DOWNLOADED_FILES_CACHE_FILE = ".better-ressource-packs-downloaded-files.txt";
    private static final Item LOADING_INDICATOR_ITEM = resolveLoadingIndicatorItem();
    private static final Class<?> RESOURCE_ID_CLASS = resolveResourceIdClass();
    private static final Object GUI_TEXTURED_PIPELINE = resolveGuiTexturedPipeline();
    private static final HttpClient ICON_HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private final Screen parent;
    private final Runnable onDownloadComplete;
    private final Map<String, IconTexture> projectIcons = new ConcurrentHashMap<>();
    private final Set<String> pendingIconLoads = ConcurrentHashMap.newKeySet();
    private final Set<String> downloadedProjectIds = ConcurrentHashMap.newKeySet();
    private final Set<String> downloadedPackFiles = ConcurrentHashMap.newKeySet();
    private final Set<String> detectedExistingProjectIds = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingExistingProjectChecks = ConcurrentHashMap.newKeySet();
    private EditBox searchBox;
    private Button searchButton;
    private Button backButton;
    private PackListWidget packList;
    private List<ModrinthApi.ModrinthProject> results = List.of();
    private String currentQuery = "";
    private Component status = Component.translatable("screen.better-ressource-packs.modrinth.status.ready");
    private boolean working;
    private boolean hasMoreResults;
    private int nextOffset;
    private int totalHits;
    private boolean initialSearchRequested;
    private ItemStack loadingIndicator = ItemStack.EMPTY;
    private PackEntry lastSelectedEntry;
    private long lastSelectedEntryAtMs;
    private boolean suppressSelectionAction;
    private boolean downloadedProjectCacheLoaded;

    public ModrinthPackBrowserScreen(Screen parent, Runnable onDownloadComplete) {
        super(Component.translatable("screen.better-ressource-packs.modrinth.title"));
        this.parent = parent;
        this.onDownloadComplete = onDownloadComplete;
    }

    @Override
    protected void init() {
        this.ensureDownloadedProjectCacheLoaded();
        int searchRowWidth = Math.min(this.width - 24, 460);
        int searchRowX = (this.width - searchRowWidth) / 2;
        int searchBoxWidth = searchRowWidth - SEARCH_BUTTON_WIDTH - 6;
        this.searchBox = this.addRenderableWidget(
            new EditBox(this.font, searchRowX, SEARCH_ROW_Y, searchBoxWidth, SEARCH_HEIGHT, Component.empty())
        );
        this.searchBox.setHint(Component.translatable("screen.better-ressource-packs.modrinth.search_hint"));
        this.searchBox.setMaxLength(80);
        this.searchBox.setValue(this.currentQuery);

        this.searchButton = this.addRenderableWidget(
            Button.builder(Component.translatable("screen.better-ressource-packs.modrinth.search"), button -> this.searchFromInput())
                .bounds(searchRowX + searchBoxWidth + 6, SEARCH_ROW_Y, SEARCH_BUTTON_WIDTH, SEARCH_HEIGHT)
                .build()
        );

        int listHeight = Math.max(80, this.height - LIST_TOP - LIST_BOTTOM_MARGIN);
        this.packList = this.addRenderableWidget(
            new PackListWidget(this.minecraft, this.width - 24, listHeight, LIST_TOP, LIST_ENTRY_HEIGHT)
        );
        this.packList.setX(12);
        this.packList.setProjects(this.results);

        int footerY = this.height - 28;
        this.backButton = this.addRenderableWidget(
            Button.builder(Component.translatable("gui.back"), button -> this.onClose())
                .bounds(12, footerY, 90, SEARCH_HEIGHT)
                .build()
        );

        this.updateWidgetState();
        if (!this.initialSearchRequested) {
            this.initialSearchRequested = true;
            this.startSearch("", false);
        }
    }

    @Override
    protected void setInitialFocus() {
        this.setInitialFocus(this.searchBox);
    }

    @Override
    public void tick() {
        super.tick();
        this.loadMoreIfNeeded();
    }

    @Override
    public void removed() {
        Minecraft client = this.minecraft;
        if (client != null) {
            for (IconTexture iconTexture : this.projectIcons.values()) {
                releaseTexture(client, iconTexture.textureId());
            }
        }
        this.projectIcons.clear();
        this.pendingIconLoads.clear();
        this.pendingExistingProjectChecks.clear();
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        this.renderMenuBackground(guiGraphics);
        super.render(guiGraphics, mouseX, mouseY, partialTick);

        guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, 10, 0xFFFFFFFF);
        int statusX = 12;
        int statusY = this.height - STATUS_Y_MARGIN;
        if (this.working) {
            guiGraphics.renderItem(this.getLoadingIndicator(), statusX, statusY - 2);
            statusX += 20;
        }
        guiGraphics.drawString(this.font, this.status, statusX, statusY, 0xFFC8C8C8, false);
        guiGraphics.drawCenteredString(
            this.font,
            Component.translatable("screen.better-ressource-packs.modrinth.double_click_hint"),
            this.width / 2,
            this.height - 20,
            0xFFB0B0B0
        );
    }

    private void searchFromInput() {
        if (this.searchBox == null) {
            return;
        }
        this.startSearch(this.searchBox.getValue().trim(), true);
    }

    private void startSearch(String query, boolean fromUserAction) {
        if (this.working || this.minecraft == null) {
            return;
        }

        this.currentQuery = query;
        if (fromUserAction && this.searchBox != null) {
            this.searchBox.setValue(query);
        }
        this.results = List.of();
        this.nextOffset = 0;
        this.totalHits = 0;
        this.hasMoreResults = true;
        if (this.packList != null) {
            this.packList.setProjects(this.results);
        }

        this.working = true;
        this.status = query.isBlank()
            ? Component.translatable("screen.better-ressource-packs.modrinth.status.loading_initial")
            : Component.translatable("screen.better-ressource-packs.modrinth.status.searching");
        this.updateWidgetState();
        this.requestSearchPage(0, false);
    }

    private void requestSearchPage(int offset, boolean append) {
        String minecraftVersion = SharedConstants.getCurrentVersion().name();
        CompletableFuture.supplyAsync(() -> {
            try {
                return ModrinthApi.searchResourcePackPage(this.currentQuery, minecraftVersion, offset, PAGE_SIZE);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }).whenComplete((page, throwable) -> this.finishSearchPage(page, throwable, append));
    }

    private void download(ModrinthApi.ModrinthProject project) {
        if (this.working || this.minecraft == null) {
            return;
        }
        if (this.isProjectDownloaded(project)) {
            return;
        }

        this.working = true;
        this.status = Component.translatable("screen.better-ressource-packs.modrinth.status.downloading", project.title());
        this.updateWidgetState();

        String minecraftVersion = SharedConstants.getCurrentVersion().name();
        Path resourcePackDirectory = this.minecraft.getResourcePackDirectory();
        CompletableFuture.supplyAsync(() -> {
            try {
                return ModrinthApi.downloadLatestPack(project, minecraftVersion, resourcePackDirectory);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }).whenComplete((downloadedPath, throwable) -> this.finishDownload(project, downloadedPath, throwable));
    }

    private void finishSearchPage(ModrinthApi.SearchPage page, Throwable throwable, boolean append) {
        Minecraft client = this.minecraft;
        if (client == null) {
            return;
        }

        client.execute(() -> {
            this.working = false;
            if (throwable != null) {
                if (!append) {
                    this.results = List.of();
                }
                this.hasMoreResults = false;
                this.status = Component.translatable(
                    "screen.better-ressource-packs.modrinth.status.failed",
                    getErrorMessage(throwable)
                );
            } else {
                if (append) {
                    List<ModrinthApi.ModrinthProject> merged = new ArrayList<>(this.results);
                    merged.addAll(page.projects());
                    this.results = List.copyOf(merged);
                } else {
                    this.results = page.projects();
                }

                this.totalHits = page.totalHits();
                this.nextOffset = this.results.size();
                if (this.totalHits > 0) {
                    this.hasMoreResults = this.nextOffset < this.totalHits;
                } else {
                    this.hasMoreResults = page.projects().size() >= page.limit();
                }
                this.status = this.results.isEmpty()
                    ? Component.translatable("screen.better-ressource-packs.modrinth.status.no_results")
                    : Component.translatable("screen.better-ressource-packs.modrinth.status.results", this.results.size());
                if (append) {
                    this.scheduleExistingPackChecks(page.projects());
                } else {
                    this.scheduleExistingPackChecks(this.results);
                }
            }

            if (this.packList != null) {
                if (append) {
                    this.packList.appendProjects(page.projects());
                } else {
                    this.packList.setProjects(this.results);
                }
            }
            this.updateWidgetState();
        });
    }

    private void finishDownload(ModrinthApi.ModrinthProject project, Path downloadedPath, Throwable throwable) {
        Minecraft client = this.minecraft;
        if (client == null) {
            return;
        }

        client.execute(() -> {
            this.working = false;
            if (throwable != null) {
                this.status = Component.translatable(
                    "screen.better-ressource-packs.modrinth.status.failed",
                    getErrorMessage(throwable)
                );
            } else {
                this.status = Component.translatable(
                    "screen.better-ressource-packs.modrinth.status.downloaded",
                    downloadedPath.getFileName().toString()
                );
                this.markProjectDownloaded(project.projectId(), downloadedPath);
                this.onDownloadComplete.run();
            }
            this.updateWidgetState();
        });
    }

    private void updateWidgetState() {
        if (this.searchButton != null) {
            this.searchButton.active = !this.working;
        }
        if (this.backButton != null) {
            this.backButton.active = !this.working;
        }
        if (this.searchBox != null) {
            this.searchBox.setEditable(!this.working);
        }
    }

    private ItemStack getLoadingIndicator() {
        if (!this.loadingIndicator.isEmpty()) {
            return this.loadingIndicator;
        }
        this.loadingIndicator = new ItemStack(LOADING_INDICATOR_ITEM);
        return this.loadingIndicator;
    }

    private boolean isProjectDownloaded(ModrinthApi.ModrinthProject project) {
        if (project == null) {
            return false;
        }
        String projectId = project.projectId();
        return this.downloadedProjectIds.contains(projectId) || this.detectedExistingProjectIds.contains(projectId);
    }

    private void markProjectDownloaded(String projectId, Path downloadedPath) {
        if ((projectId == null || projectId.isBlank()) && downloadedPath == null) {
            return;
        }

        boolean changed = false;
        if (projectId != null && !projectId.isBlank()) {
            changed |= this.downloadedProjectIds.add(projectId);
        }
        if (downloadedPath != null && downloadedPath.getFileName() != null) {
            String fileName = downloadedPath.getFileName().toString().trim();
            if (!fileName.isBlank()) {
                changed |= this.downloadedPackFiles.add(fileName);
            }
        }

        if (changed) {
            this.saveDownloadedCaches();
        }
    }

    private void ensureDownloadedProjectCacheLoaded() {
        if (this.downloadedProjectCacheLoaded || this.minecraft == null) {
            return;
        }
        this.downloadedProjectCacheLoaded = true;
        this.loadCacheFile(this.getDownloadedProjectsCachePath(), this.downloadedProjectIds);
        this.loadCacheFile(this.getDownloadedPackFilesCachePath(), this.downloadedPackFiles);
    }

    private void scheduleExistingPackChecks(List<ModrinthApi.ModrinthProject> projects) {
        if (projects == null || projects.isEmpty() || this.minecraft == null) {
            return;
        }

        String minecraftVersion = SharedConstants.getCurrentVersion().name();
        Path resourcePackDirectory = this.minecraft.getResourcePackDirectory();
        if (resourcePackDirectory == null) {
            return;
        }

        for (ModrinthApi.ModrinthProject project : projects) {
            if (project == null) {
                continue;
            }
            String projectId = project.projectId();
            if (projectId == null || projectId.isBlank()) {
                continue;
            }
            if (this.downloadedProjectIds.contains(projectId) || this.detectedExistingProjectIds.contains(projectId)) {
                continue;
            }
            if (!this.pendingExistingProjectChecks.add(projectId)) {
                continue;
            }

            CompletableFuture.supplyAsync(() -> {
                try {
                    return ModrinthApi.hasCompatiblePackAlreadyPresent(project, minecraftVersion, resourcePackDirectory);
                } catch (Exception ignored) {
                    return false;
                }
            }).whenComplete((exists, throwable) -> {
                Minecraft client = this.minecraft;
                if (client == null) {
                    this.pendingExistingProjectChecks.remove(projectId);
                    return;
                }

                client.execute(() -> {
                    try {
                        if (throwable == null && Boolean.TRUE.equals(exists)) {
                            this.detectedExistingProjectIds.add(projectId);
                        }
                    } finally {
                        this.pendingExistingProjectChecks.remove(projectId);
                    }
                });
            });
        }
    }

    private void saveDownloadedCaches() {
        Path cachePath = this.getDownloadedProjectsCachePath();
        Path filesCachePath = this.getDownloadedPackFilesCachePath();
        if (cachePath == null || filesCachePath == null) {
            return;
        }

        try {
            Files.createDirectories(cachePath.getParent());
            List<String> ids = new ArrayList<>(this.downloadedProjectIds);
            ids.sort(Comparator.naturalOrder());
            Files.write(cachePath, ids, StandardCharsets.UTF_8);

            List<String> files = new ArrayList<>(this.downloadedPackFiles);
            files.sort(Comparator.naturalOrder());
            Files.write(filesCachePath, files, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // Ignore cache write errors.
        }
    }

    private void loadCacheFile(Path cachePath, Set<String> targetSet) {
        if (cachePath == null || !Files.exists(cachePath)) {
            return;
        }

        try {
            List<String> lines = Files.readAllLines(cachePath, StandardCharsets.UTF_8);
            for (String line : lines) {
                String value = line == null ? "" : line.trim();
                if (!value.isBlank()) {
                    targetSet.add(value);
                }
            }
        } catch (IOException ignored) {
            // Ignore malformed/missing cache file.
        }
    }

    private Path getDownloadedProjectsCachePath() {
        if (this.minecraft == null) {
            return null;
        }
        Path resourcePackDirectory = this.minecraft.getResourcePackDirectory();
        if (resourcePackDirectory == null) {
            return null;
        }
        return resourcePackDirectory.resolve(DOWNLOADED_PROJECTS_CACHE_FILE);
    }

    private Path getDownloadedPackFilesCachePath() {
        if (this.minecraft == null) {
            return null;
        }
        Path resourcePackDirectory = this.minecraft.getResourcePackDirectory();
        if (resourcePackDirectory == null) {
            return null;
        }
        return resourcePackDirectory.resolve(DOWNLOADED_FILES_CACHE_FILE);
    }

    private void requestProjectIcon(ModrinthApi.ModrinthProject project) {
        String iconUrl = project.iconUrl();
        if (iconUrl == null || iconUrl.isBlank() || this.minecraft == null) {
            return;
        }

        String projectId = project.projectId();
        if (this.projectIcons.containsKey(projectId) || !this.pendingIconLoads.add(projectId)) {
            return;
        }

        CompletableFuture.supplyAsync(() -> fetchIcon(iconUrl)).thenAccept(loadedIcon -> {
            if (loadedIcon == null) {
                this.pendingIconLoads.remove(projectId);
                return;
            }

            Minecraft client = this.minecraft;
            if (client == null) {
                loadedIcon.image().close();
                this.pendingIconLoads.remove(projectId);
                return;
            }

            client.execute(() -> {
                try {
                    Object textureId = createIconTextureId(projectId);
                    if (textureId == null || this.projectIcons.containsKey(projectId)) {
                        loadedIcon.image().close();
                        return;
                    }

                    DynamicTexture dynamicTexture = new DynamicTexture(
                        () -> "modrinth-pack-icon-" + projectId,
                        loadedIcon.image()
                    );
                    dynamicTexture.upload();
                    registerTexture(client, textureId, dynamicTexture);
                    this.projectIcons.put(projectId, new IconTexture(textureId, loadedIcon.width(), loadedIcon.height()));
                } finally {
                    this.pendingIconLoads.remove(projectId);
                }
            });
        }).exceptionally(throwable -> {
            this.pendingIconLoads.remove(projectId);
            return null;
        });
    }

    private static LoadedIcon fetchIcon(String iconUrl) {
        for (String candidateUrl : iconUrlCandidates(iconUrl)) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(candidateUrl))
                    .header("User-Agent", "better-ressource-packs/1.0.0")
                    .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                    .GET()
                    .timeout(Duration.ofSeconds(20))
                    .build();
                HttpResponse<InputStream> response = ICON_HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    continue;
                }

                try (InputStream stream = response.body()) {
                    byte[] bytes = stream.readAllBytes();
                    NativeImage image = decodeNativeImage(bytes);
                    if (image != null) {
                        return new LoadedIcon(image, image.getWidth(), image.getHeight());
                    }
                }
            } catch (Exception ignored) {
                // Try next candidate URL/format.
            }
        }
        return null;
    }

    private static NativeImage decodeNativeImage(byte[] bytes) {
        try {
            return NativeImage.read(bytes);
        } catch (Exception ignored) {
            // Fallback to ImageIO (WEBP plugin) for formats NativeImage cannot decode directly.
        }

        try {
            ImageIO.setUseCache(false);
            BufferedImage bufferedImage = ImageIO.read(new ByteArrayInputStream(bytes));
            if (bufferedImage == null) {
                return null;
            }

            int width = bufferedImage.getWidth();
            int height = bufferedImage.getHeight();
            NativeImage nativeImage = new NativeImage(NativeImage.Format.RGBA, width, height, false);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    nativeImage.setPixel(x, y, bufferedImage.getRGB(x, y));
                }
            }
            return nativeImage;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static List<String> iconUrlCandidates(String iconUrl) {
        String base = iconUrl == null ? "" : iconUrl.trim();
        if (base.isBlank()) {
            return List.of();
        }

        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        candidates.add(base);

        if (!base.contains("format=")) {
            candidates.add(base + (base.contains("?") ? "&" : "?") + "format=png");
        }

        int queryIndex = base.indexOf('?');
        String path = queryIndex >= 0 ? base.substring(0, queryIndex) : base;
        String query = queryIndex >= 0 ? base.substring(queryIndex) : "";
        if (path.toLowerCase(Locale.ROOT).endsWith(".webp")) {
            candidates.add(path.replaceAll("(?i)\\.webp$", ".png") + query);
        }

        return List.copyOf(candidates);
    }

    private static Object createIconTextureId(String projectId) {
        String safePath = projectId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
        if (safePath.isBlank()) {
            return null;
        }
        return parseResourceId("better-ressource-packs:modrinth/" + safePath);
    }

    private void renderProjectIcon(GuiGraphics guiGraphics, ModrinthApi.ModrinthProject project, int x, int y, int size) {
        IconTexture iconTexture = this.projectIcons.get(project.projectId());
        if (iconTexture != null && blitTexture(guiGraphics, iconTexture, x, y, size)) {
            return;
        }

        this.requestProjectIcon(project);
        guiGraphics.fill(x, y, x + size, y + size, 0xFF252525);
        guiGraphics.renderItem(this.getLoadingIndicator(), x + (size - 16) / 2, y + (size - 16) / 2);
    }

    private static Item resolveLoadingIndicatorItem() {
        try {
            Field amethystShardField = Items.class.getField("AMETHYST_SHARD");
            Object item = amethystShardField.get(null);
            if (item instanceof Item resolvedItem) {
                return resolvedItem;
            }
        } catch (Exception ignored) {
            // Older versions may not contain amethyst shard.
        }
        return Items.NETHER_STAR;
    }

    private static Class<?> resolveResourceIdClass() {
        for (String className : List.of(
            "net.minecraft.resources.Identifier",
            "net.minecraft.resources.ResourceLocation"
        )) {
            try {
                return Class.forName(className);
            } catch (ClassNotFoundException ignored) {
                // Try next class.
            }
        }
        return null;
    }

    private static Object parseResourceId(String fullId) {
        if (RESOURCE_ID_CLASS == null || fullId == null || fullId.isBlank()) {
            return null;
        }

        for (String methodName : List.of("parse", "tryParse", "of")) {
            try {
                Method method = RESOURCE_ID_CLASS.getMethod(methodName, String.class);
                if (Modifier.isStatic(method.getModifiers())) {
                    Object parsed = method.invoke(null, fullId);
                    if (parsed != null) {
                        return parsed;
                    }
                }
            } catch (Exception ignored) {
                // Try next parser.
            }
        }

        int separator = fullId.indexOf(':');
        if (separator > 0 && separator < fullId.length() - 1) {
            String namespace = fullId.substring(0, separator);
            String path = fullId.substring(separator + 1);
            for (String methodName : List.of("fromNamespaceAndPath", "of", "create")) {
                try {
                    Method method = RESOURCE_ID_CLASS.getMethod(methodName, String.class, String.class);
                    if (Modifier.isStatic(method.getModifiers())) {
                        Object parsed = method.invoke(null, namespace, path);
                        if (parsed != null) {
                            return parsed;
                        }
                    }
                } catch (Exception ignored) {
                    // Try next parser.
                }
            }
        }

        return null;
    }

    private static Object resolveGuiTexturedPipeline() {
        try {
            Class<?> renderPipelinesClass = Class.forName("net.minecraft.client.renderer.RenderPipelines");
            Field guiTexturedField = renderPipelinesClass.getField("GUI_TEXTURED");
            return guiTexturedField.get(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void registerTexture(Minecraft client, Object textureId, DynamicTexture texture) {
        if (client == null || textureId == null || texture == null) {
            return;
        }
        invokeCompatibleMethod(client.getTextureManager(), "register", textureId, texture);
    }

    private static void releaseTexture(Minecraft client, Object textureId) {
        if (client == null || textureId == null) {
            return;
        }
        invokeCompatibleMethod(client.getTextureManager(), "release", textureId);
    }

    private static boolean blitTexture(GuiGraphics guiGraphics, IconTexture iconTexture, int x, int y, int size) {
        if (guiGraphics == null || iconTexture == null || iconTexture.textureId() == null) {
            return false;
        }

        if (GUI_TEXTURED_PIPELINE != null && invokeCompatibleMethod(
            guiGraphics,
            "blit",
            GUI_TEXTURED_PIPELINE,
            iconTexture.textureId(),
            x,
            y,
            0.0F,
            0.0F,
            size,
            size,
            iconTexture.width(),
            iconTexture.height(),
            iconTexture.width(),
            iconTexture.height()
        )) {
            return true;
        }

        return invokeCompatibleMethod(
            guiGraphics,
            "blit",
            iconTexture.textureId(),
            x,
            y,
            0.0F,
            0.0F,
            size,
            size,
            iconTexture.width(),
            iconTexture.height(),
            iconTexture.width(),
            iconTexture.height()
        );
    }

    private static boolean invokeCompatibleMethod(Object target, String methodName, Object... args) {
        if (target == null) {
            return false;
        }

        Method[] methods = target.getClass().getMethods();
        for (Method method : methods) {
            if (!method.getName().equals(methodName)) {
                continue;
            }

            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length != args.length) {
                continue;
            }

            Object[] convertedArgs = convertArguments(parameterTypes, args);
            if (convertedArgs == null) {
                continue;
            }

            try {
                method.invoke(target, convertedArgs);
                return true;
            } catch (Exception ignored) {
                // Try next overload.
            }
        }

        return false;
    }

    private static int invokeIntMethodIfPresent(Object target, String methodName, int fallback) {
        if (target == null || methodName == null || methodName.isBlank()) {
            return fallback;
        }
        try {
            Method method = target.getClass().getMethod(methodName);
            Object value = method.invoke(target);
            if (value instanceof Number number) {
                return number.intValue();
            }
        } catch (Exception ignored) {
            // Method is not present on this version.
        }
        return fallback;
    }

    private static Object[] convertArguments(Class<?>[] parameterTypes, Object[] args) {
        Object[] converted = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object value = convertArgument(parameterTypes[i], args[i]);
            if (value == UnconvertibleValue.INSTANCE) {
                return null;
            }
            converted[i] = value;
        }
        return converted;
    }

    private static Object convertArgument(Class<?> parameterType, Object argument) {
        if (argument == null) {
            return parameterType.isPrimitive() ? UnconvertibleValue.INSTANCE : null;
        }

        Class<?> boxedParameterType = box(parameterType);
        if (boxedParameterType.isInstance(argument)) {
            return argument;
        }

        if (Number.class.isAssignableFrom(boxedParameterType) && argument instanceof Number number) {
            if (boxedParameterType == Integer.class) {
                return number.intValue();
            }
            if (boxedParameterType == Float.class) {
                return number.floatValue();
            }
            if (boxedParameterType == Double.class) {
                return number.doubleValue();
            }
            if (boxedParameterType == Long.class) {
                return number.longValue();
            }
            if (boxedParameterType == Short.class) {
                return number.shortValue();
            }
            if (boxedParameterType == Byte.class) {
                return number.byteValue();
            }
        }

        if (boxedParameterType == Boolean.class && argument instanceof Boolean) {
            return argument;
        }
        if (boxedParameterType == Character.class && argument instanceof Character) {
            return argument;
        }

        return UnconvertibleValue.INSTANCE;
    }

    private static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == int.class) {
            return Integer.class;
        }
        if (type == float.class) {
            return Float.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == short.class) {
            return Short.class;
        }
        if (type == byte.class) {
            return Byte.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == char.class) {
            return Character.class;
        }
        return type;
    }

    private enum UnconvertibleValue {
        INSTANCE
    }

    private static String getErrorMessage(Throwable throwable) {
        Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
            ? throwable.getCause()
            : throwable;
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    private void loadMoreIfNeeded() {
        if (this.packList == null || this.working || !this.hasMoreResults || this.results.isEmpty()) {
            return;
        }
        if (!this.packList.isNearBottom(LOAD_MORE_SCROLL_THRESHOLD)) {
            return;
        }

        this.working = true;
        this.status = Component.translatable("screen.better-ressource-packs.modrinth.status.loading_more");
        this.updateWidgetState();
        this.requestSearchPage(this.nextOffset, true);
    }

    private final class PackListWidget extends ObjectSelectionList<PackEntry> {
        private PackListWidget(Minecraft minecraft, int width, int height, int y, int itemHeight) {
            super(minecraft, width, height, y, itemHeight);
            this.centerListVertically = false;
        }

        @Override
        public int getRowWidth() {
            return this.width - 12;
        }

        @Override
        protected int scrollBarX() {
            return this.getRight() - 6;
        }

        private void setProjects(List<ModrinthApi.ModrinthProject> projects) {
            this.clearEntries();
            PackEntry firstEntry = null;
            for (ModrinthApi.ModrinthProject project : projects) {
                PackEntry entry = new PackEntry(project);
                if (firstEntry == null) {
                    firstEntry = entry;
                }
                this.addEntry(entry);
            }
            ModrinthPackBrowserScreen.this.suppressSelectionAction = true;
            try {
                this.setSelected(firstEntry);
            } finally {
                ModrinthPackBrowserScreen.this.suppressSelectionAction = false;
            }
            ModrinthPackBrowserScreen.this.lastSelectedEntry = null;
            ModrinthPackBrowserScreen.this.lastSelectedEntryAtMs = 0L;
            this.setScrollAmount(0.0D);
        }

        private void appendProjects(List<ModrinthApi.ModrinthProject> projects) {
            for (ModrinthApi.ModrinthProject project : projects) {
                this.addEntry(new PackEntry(project));
            }
        }

        private boolean isNearBottom(double thresholdPixels) {
            return this.maxScrollAmount() - this.scrollAmount() <= thresholdPixels;
        }

        public void setSelected(PackEntry entry) {
            super.setSelected(entry);
            ModrinthPackBrowserScreen.this.updateWidgetState();
            if (ModrinthPackBrowserScreen.this.suppressSelectionAction || entry == null) {
                return;
            }

            long now = System.currentTimeMillis();
            if (entry == ModrinthPackBrowserScreen.this.lastSelectedEntry
                && (now - ModrinthPackBrowserScreen.this.lastSelectedEntryAtMs) <= ENTRY_DOUBLE_CLICK_WINDOW_MS) {
                ModrinthPackBrowserScreen.this.lastSelectedEntry = null;
                ModrinthPackBrowserScreen.this.lastSelectedEntryAtMs = 0L;
                if (!ModrinthPackBrowserScreen.this.working && !ModrinthPackBrowserScreen.this.isProjectDownloaded(entry.project)) {
                    ModrinthPackBrowserScreen.this.download(entry.project);
                }
                return;
            }

            ModrinthPackBrowserScreen.this.lastSelectedEntry = entry;
            ModrinthPackBrowserScreen.this.lastSelectedEntryAtMs = now;
        }
    }

    private final class PackEntry extends ObjectSelectionList.Entry<PackEntry> {
        private final ModrinthApi.ModrinthProject project;
        private int lastRowX;
        private int lastRowY;
        private int lastRowWidth;
        private int lastRowHeight;

        private PackEntry(ModrinthApi.ModrinthProject project) {
            this.project = project;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.project.title() + ". " + this.project.description());
        }

        public void render(
            GuiGraphics guiGraphics,
            int index,
            int rowY,
            int rowX,
            int rowWidth,
            int rowHeight,
            int mouseX,
            int mouseY,
            boolean hovered,
            float partialTick
        ) {
            this.lastRowX = rowX;
            this.lastRowY = rowY;
            this.lastRowWidth = rowWidth;
            this.lastRowHeight = rowHeight;
            this.renderRow(guiGraphics, rowX, rowY, rowWidth, rowHeight, mouseX, mouseY, hovered, partialTick);
        }

        public void renderContent(GuiGraphics guiGraphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
            int rowX = invokeIntMethodIfPresent(this, "getContentX", this.lastRowX);
            int rowY = invokeIntMethodIfPresent(this, "getContentY", this.lastRowY);
            int rowWidth = invokeIntMethodIfPresent(this, "getContentWidth", this.lastRowWidth);
            int rowHeight = invokeIntMethodIfPresent(this, "getContentHeight", this.lastRowHeight);
            this.lastRowX = rowX;
            this.lastRowY = rowY;
            this.lastRowWidth = rowWidth;
            this.lastRowHeight = rowHeight;
            this.renderRow(guiGraphics, rowX, rowY, rowWidth, rowHeight, mouseX, mouseY, hovered, partialTick);
        }

        private void renderRow(
            GuiGraphics guiGraphics,
            int rowX,
            int rowY,
            int rowWidth,
            int rowHeight,
            int mouseX,
            int mouseY,
            boolean hovered,
            float partialTick
        ) {
            boolean selected = ModrinthPackBrowserScreen.this.packList != null
                && ModrinthPackBrowserScreen.this.packList.getSelected() == this;

            if (hovered) {
                guiGraphics.fill(rowX, rowY, rowX + rowWidth, rowY + rowHeight, 0x2AFFFFFF);
            } else if (selected) {
                guiGraphics.fill(rowX, rowY, rowX + rowWidth, rowY + rowHeight, 0x1F6FB2FF);
            }

            int iconX = rowX + 4;
            int iconY = rowY + (rowHeight - ICON_SIZE) / 2;
            ModrinthPackBrowserScreen.this.renderProjectIcon(guiGraphics, this.project, iconX, iconY, ICON_SIZE);

            int textRight = rowX + rowWidth - 8;

            int textX = iconX + ICON_SIZE + 8;
            int textWidth = Math.max(40, textRight - textX);
            boolean alreadyDownloaded = ModrinthPackBrowserScreen.this.isProjectDownloaded(this.project);
            String title = ModrinthPackBrowserScreen.this.font.plainSubstrByWidth(this.project.title(), textWidth);
            int titleColor = alreadyDownloaded ? 0xFF55FF55 : 0xFFFFFFFF;
            guiGraphics.drawString(ModrinthPackBrowserScreen.this.font, title, textX, rowY + 8, titleColor, false);

            String description = this.project.description().isBlank()
                ? Component.translatable("screen.better-ressource-packs.modrinth.no_description").getString()
                : this.project.description();
            String shortDescription = ModrinthPackBrowserScreen.this.font.plainSubstrByWidth(description, textWidth);
            guiGraphics.drawString(ModrinthPackBrowserScreen.this.font, shortDescription, textX, rowY + 24, 0xFFA6A6A6, false);
        }
    }

    private record IconTexture(Object textureId, int width, int height) {
    }

    private record LoadedIcon(NativeImage image, int width, int height) {
    }
}
