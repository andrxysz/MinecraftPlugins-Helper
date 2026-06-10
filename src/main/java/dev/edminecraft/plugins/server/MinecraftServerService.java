package dev.edminecraft.plugins.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.util.messages.MessageBusConnection;
import dev.edminecraft.plugins.settings.MinecraftDevSettings;
import org.jetbrains.annotations.NotNull;

import java.awt.Desktop;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class MinecraftServerService implements Disposable {
    private static final Logger LOG = Logger.getInstance(MinecraftServerService.class);
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final String DEFAULT_CLIENT_VERSION = "1.8.9";
    private static final String DEV_CLIENT_USERNAME = "Dev";
    private static final Set<String> WATCHED_PROJECT_EXTENSIONS = Set.of(
        ".java", ".kt", ".kts", ".gradle", ".yml", ".yaml", ".json", ".properties", ".xml"
    );

    private final Project project;
    private final Object lock = new Object();
    private final List<Consumer<String>> logListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService worker = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "ED Minecraft Dev Server");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ED Minecraft Restart Debounce");
        thread.setDaemon(true);
        return thread;
    });

    private Process process;
    private Process clientProcess;
    private ScheduledFuture<?> pendingRestart;
    private boolean reconnectClientWhenServerReady;

    public MinecraftServerService(@NotNull Project project) {
        this.project = project;
        installProjectWatcher();
    }

    public static MinecraftServerService getInstance(@NotNull Project project) {
        return project.getService(MinecraftServerService.class);
    }

    public void addLogListener(@NotNull Consumer<String> listener) {
        logListeners.add(listener);
    }

    public void removeLogListener(@NotNull Consumer<String> listener) {
        logListeners.remove(listener);
    }

    public List<String> listInstalledMinecraftVersions() {
        Path minecraftRoot = findMinecraftRoot();
        if (minecraftRoot == null) {
            return List.of(DEFAULT_CLIENT_VERSION);
        }

        Path versionsRoot = minecraftRoot.resolve("versions");
        if (!Files.isDirectory(versionsRoot)) {
            return List.of(DEFAULT_CLIENT_VERSION);
        }

        List<String> versions = new ArrayList<>();
        try (Stream<Path> paths = Files.list(versionsRoot)) {
            paths.filter(Files::isDirectory)
                .map(path -> path.getFileName().toString())
                .filter(version -> isLaunchableMinecraftVersion(versionsRoot, version))
                .forEach(versions::add);
        } catch (IOException exception) {
            LOG.warn(exception);
        }

        versions.sort(this::compareMinecraftVersionsDescending);
        if (versions.isEmpty()) {
            versions.add(DEFAULT_CLIENT_VERSION);
        }
        return versions;
    }

    public Path getServerRoot() {
        String basePath = project.getBasePath();
        if (basePath == null || basePath.isBlank()) {
            return Path.of(System.getProperty("user.home"), ".ed-minecraft-dev", project.getName(), "server");
        }
        return Path.of(basePath, ".ed-minecraft-dev", "server");
    }

    public boolean isRunning() {
        synchronized (lock) {
            return isRunningLocked();
        }
    }

    public void startServer() {
        worker.execute(this::startServerSafely);
    }

    public void stopServer() {
        worker.execute(this::stopServerSafely);
    }

    public void restartServer(@NotNull String reason) {
        worker.execute(() -> restartServerSafely(reason));
    }

    public void sendServerCommand(@NotNull String command) {
        worker.execute(() -> sendServerCommandSafely(command));
    }

    public void requestRestart(@NotNull String reason) {
        if (!isRunning()) {
            return;
        }

        int delayMillis = Math.max(250, settings().restartDebounceMillis);
        synchronized (lock) {
            if (pendingRestart != null) {
                pendingRestart.cancel(false);
            }
            pendingRestart = scheduler.schedule(
                () -> worker.execute(() -> restartServerSafely(reason)),
                delayMillis,
                TimeUnit.MILLISECONDS
            );
        }
        appendLog("Restart scheduled: " + reason);
    }

    public void launchMinecraftClient() {
        worker.execute(this::launchMinecraftClientSafely);
    }

    public void openServerFolder() {
        worker.execute(() -> {
            try {
                Files.createDirectories(getServerRoot());
                if (Desktop.isDesktopSupported()) {
                    Desktop.getDesktop().open(getServerRoot().toFile());
                } else {
                    appendLog("Desktop integration is not available. Server folder: " + getServerRoot());
                }
            } catch (IOException exception) {
                LOG.warn(exception);
                appendLog("Failed to open server folder: " + exception.getMessage());
            }
        });
    }

    @Override
    public void dispose() {
        synchronized (lock) {
            if (pendingRestart != null) {
                pendingRestart.cancel(false);
                pendingRestart = null;
            }
        }
        stopClientProcess();
        stopServerSafely();
        scheduler.shutdownNow();
        worker.shutdownNow();
    }

    private void installProjectWatcher() {
        MessageBusConnection connection = project.getMessageBus().connect(this);
        connection.subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
            @Override
            public void after(@NotNull List<? extends VFileEvent> events) {
                boolean artifactChanged = events.stream().anyMatch(MinecraftServerService.this::isBuildArtifactChange);
                if (artifactChanged) {
                    requestRestart("compiled plugin artifact changed");
                    return;
                }

                if (events.stream().anyMatch(MinecraftServerService.this::isRelevantProjectChange)) {
                    appendLog("Project files changed. Waiting for Maven/Gradle to compile a new plugin JAR before restarting.");
                }
            }
        });
    }

    private boolean isRelevantProjectChange(@NotNull VFileEvent event) {
        String basePathText = project.getBasePath();
        if (basePathText == null || basePathText.isBlank()) {
            return false;
        }

        Path basePath = Path.of(basePathText).toAbsolutePath().normalize();
        Path eventPath;
        try {
            eventPath = Path.of(event.getPath()).toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
            return false;
        }

        if (!eventPath.startsWith(basePath)) {
            return false;
        }
        if (eventPath.startsWith(getServerRoot().toAbsolutePath().normalize())) {
            return false;
        }

        String fileName = eventPath.getFileName() == null ? "" : eventPath.getFileName().toString().toLowerCase(Locale.ROOT);
        return WATCHED_PROJECT_EXTENSIONS.stream().anyMatch(fileName::endsWith);
    }

    private boolean isBuildArtifactChange(@NotNull VFileEvent event) {
        String basePathText = project.getBasePath();
        if (basePathText == null || basePathText.isBlank()) {
            return false;
        }

        Path basePath = Path.of(basePathText).toAbsolutePath().normalize();
        Path eventPath;
        try {
            eventPath = Path.of(event.getPath()).toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
            return false;
        }

        if (!eventPath.startsWith(basePath) || !isPluginJarCandidate(eventPath)) {
            return false;
        }
        if (eventPath.startsWith(getServerRoot().toAbsolutePath().normalize())) {
            return false;
        }

        Path gradleArtifacts = basePath.resolve("build").resolve("libs").toAbsolutePath().normalize();
        Path mavenArtifacts = basePath.resolve("target").toAbsolutePath().normalize();
        return eventPath.startsWith(gradleArtifacts) || eventPath.startsWith(mavenArtifacts);
    }

    private void startServerSafely() {
        try {
            startServerBlocking();
        } catch (IOException exception) {
            LOG.warn(exception);
            appendLog("Failed to start server: " + exception.getMessage());
        }
    }

    private void stopServerSafely() {
        try {
            stopServerBlocking();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            appendLog("Server stop interrupted.");
        } catch (IOException exception) {
            LOG.warn(exception);
            appendLog("Failed to stop server: " + exception.getMessage());
        }
    }

    private void restartServerSafely(@NotNull String reason) {
        appendLog("Restarting server: " + reason);
        boolean reconnectClient = isClientRunning();
        if (reconnectClient) {
            appendLog("Managed Minecraft client will reconnect after the server is ready.");
            synchronized (lock) {
                reconnectClientWhenServerReady = true;
            }
            stopClientProcess();
        }

        try {
            stopServerBlocking();
            startServerBlocking();
            if (reconnectClient) {
                scheduleClientReconnectFallback();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            appendLog("Server restart interrupted.");
        } catch (IOException exception) {
            LOG.warn(exception);
            appendLog("Failed to restart server: " + exception.getMessage());
        }
    }

    private void sendServerCommandSafely(@NotNull String command) {
        String trimmed = command.trim();
        if (trimmed.isEmpty()) {
            return;
        }

        Process current;
        synchronized (lock) {
            current = process;
        }

        if (current == null || !current.isAlive()) {
            appendLog("Cannot send command; server is not running.");
            return;
        }

        try {
            OutputStream input = current.getOutputStream();
            input.write((trimmed + "\n").getBytes(StandardCharsets.UTF_8));
            input.flush();
            appendLog("> " + trimmed);
        } catch (IOException exception) {
            LOG.warn(exception);
            appendLog("Failed to send command: " + exception.getMessage());
        }
    }

    private void launchMinecraftClientSafely() {
        String basePathText = project.getBasePath();
        if (basePathText == null || basePathText.isBlank()) {
            appendLog("Cannot run Minecraft client because the project has no base path.");
            return;
        }

        Path basePath = Path.of(basePathText).toAbsolutePath().normalize();
        if (isClientRunning()) {
            appendLog("Minecraft client is already running from this IDE session.");
            return;
        }

        Path gradleWrapper = findGradleWrapper(basePath);
        if (gradleWrapper != null && hasGradleRunClient(basePath)) {
            try {
                startGradleRunClient(basePath, gradleWrapper);
            } catch (IOException exception) {
                LOG.warn(exception);
                appendLog("Failed to run Gradle runClient: " + exception.getMessage());
            }
            return;
        }

        if (Files.isRegularFile(basePath.resolve("pom.xml"))) {
            appendLog("Maven Spigot/Paper plugins usually do not provide a Minecraft runClient task.");
        } else {
            appendLog("No Gradle runClient task was detected in this project.");
        }

        try {
            startVanillaMinecraftClient(basePath);
        } catch (IOException exception) {
            LOG.warn(exception);
            appendLog("Failed to start Minecraft " + DEFAULT_CLIENT_VERSION + " directly: " + exception.getMessage());
        }
    }

    private void startServerBlocking() throws IOException {
        MinecraftDevSettings.SettingsState state = settings();
        Path spigotJar = Path.of(Objects.toString(state.spigotJarPath, "")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(spigotJar)) {
            appendLog("Select a valid Spigot/Paper JAR before starting.");
            return;
        }

        synchronized (lock) {
            if (isRunningLocked()) {
                appendLog("Server is already running.");
                return;
            }
        }

        Path serverRoot = getServerRoot();
        prepareServerDirectory(serverRoot, state);
        syncBuiltPluginArtifact(serverRoot.resolve("plugins"));

        ProcessBuilder builder = new ProcessBuilder(
            resolveJavaCommand(),
            "-Xms256M",
            "-Xmx768M",
            "-jar",
            spigotJar.toString(),
            "nogui"
        );
        builder.directory(serverRoot.toFile());
        builder.redirectErrorStream(true);

        Process started = builder.start();
        synchronized (lock) {
            process = started;
        }

        appendLog("Server started on localhost:" + state.serverPort + ".");
        pipeServerOutput(started);
        watchProcessExit(started);
    }

    private void startGradleRunClient(@NotNull Path basePath, @NotNull Path gradleWrapper) throws IOException {
        List<String> command = new ArrayList<>();
        if (isWindows() && gradleWrapper.getFileName().toString().endsWith(".bat")) {
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(gradleWrapper.toString());
        command.add("runClient");

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(basePath.toFile());
        builder.redirectErrorStream(true);

        Process started = builder.start();
        synchronized (lock) {
            clientProcess = started;
        }

        appendLog("Started Minecraft client with Gradle runClient. Connect to localhost:" + settings().serverPort + ".");
        pipeClientOutput(started);
        watchClientExit(started);
    }

    private void startVanillaMinecraftClient(@NotNull Path basePath) throws IOException {
        String clientVersion = selectedMinecraftVersion();
        Path minecraftRoot = findMinecraftRoot();
        if (minecraftRoot == null) {
            appendLog("Minecraft folder was not found. Expected %APPDATA%\\.minecraft on Windows.");
            return;
        }

        Path versionRoot = minecraftRoot.resolve("versions").resolve(clientVersion);
        Path versionJson = versionRoot.resolve(clientVersion + ".json");
        Path versionJar = versionRoot.resolve(clientVersion + ".jar");
        if (!Files.isRegularFile(versionJson) || !Files.isRegularFile(versionJar)) {
            appendLog("Minecraft " + clientVersion + " is not installed locally.");
            appendLog("Install/run version " + clientVersion + " once in the official launcher, then use Run Client again.");
            return;
        }

        JsonObject version = readJsonObject(versionJson);
        String mainClass = getRequiredString(version, "mainClass", versionJson);
        Path assetsRoot = minecraftRoot.resolve("assets");
        String assetIndex = getString(version, "assets", clientVersion);
        Path assetIndexPath = assetsRoot.resolve("indexes").resolve(assetIndex + ".json");
        if (!Files.isRegularFile(assetIndexPath)) {
            appendLog("Minecraft assets for " + clientVersion + " are missing: " + assetIndexPath);
            appendLog("Run version " + clientVersion + " once in the official launcher to download assets.");
            return;
        }

        Path gameDir = getClientGameDir();
        Path nativesDir = getClientNativesDir(clientVersion);
        Files.createDirectories(gameDir);
        MinecraftRuntimeFiles runtimeFiles = collectMinecraftRuntimeFiles(version, minecraftRoot, versionJar);
        if (!runtimeFiles.missingFiles().isEmpty()) {
            appendLog("Minecraft " + clientVersion + " is missing " + runtimeFiles.missingFiles().size() + " runtime file(s).");
            runtimeFiles.missingFiles().stream()
                .limit(5)
                .forEach(path -> appendLog("Missing: " + path));
            appendLog("Run version " + clientVersion + " once in the official launcher, then use Run Client again.");
            return;
        }

        extractNativeArchives(runtimeFiles.nativeArchives(), nativesDir);

        List<String> command = new ArrayList<>();
        command.add(resolveMinecraftClientJavaCommand(minecraftRoot, getRequiredJavaMajor(version)));
        command.add("-Xms512M");
        command.add("-Xmx1024M");
        command.add("-Djava.library.path=" + nativesDir);
        command.add("-cp");
        command.add(String.join(File.pathSeparator, runtimeFiles.classpath()));
        command.add(mainClass);
        command.addAll(buildMinecraftGameArguments(version, minecraftRoot, gameDir, assetsRoot, assetIndex, clientVersion));
        command.add("--server");
        command.add("localhost");
        command.add("--port");
        command.add(Integer.toString(settings().serverPort));

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(gameDir.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            environment.putIfAbsent("APPDATA", appData);
        }

        Process started = builder.start();
        synchronized (lock) {
            clientProcess = started;
        }

        appendLog("Started Minecraft " + clientVersion + " directly. Connecting to localhost:" + settings().serverPort + ".");
        pipeClientOutput(started);
        watchClientExit(started);
    }

    private void stopServerBlocking() throws InterruptedException, IOException {
        Process current;
        synchronized (lock) {
            current = process;
            if (current == null || !current.isAlive()) {
                process = null;
                return;
            }
        }

        appendLog("Stopping server...");
        OutputStream input = current.getOutputStream();
        input.write("stop\n".getBytes(StandardCharsets.UTF_8));
        input.flush();

        if (!current.waitFor(12, TimeUnit.SECONDS)) {
            appendLog("Server did not stop in time; terminating process.");
            current.destroy();
            if (!current.waitFor(4, TimeUnit.SECONDS)) {
                current.destroyForcibly();
            }
        }

        synchronized (lock) {
            if (process == current) {
                process = null;
            }
        }
        appendLog("Server stopped.");
    }

    private void prepareServerDirectory(@NotNull Path serverRoot, @NotNull MinecraftDevSettings.SettingsState state) throws IOException {
        Files.createDirectories(serverRoot);
        Files.createDirectories(serverRoot.resolve("plugins"));
        Files.writeString(serverRoot.resolve("eula.txt"), "eula=true%n".formatted(), StandardCharsets.UTF_8);
        Files.writeString(serverRoot.resolve("ops.json"), "[]%n".formatted(), StandardCharsets.UTF_8);
        Files.writeString(serverRoot.resolve("whitelist.json"), "[]%n".formatted(), StandardCharsets.UTF_8);

        Properties properties = new Properties();
        properties.setProperty("server-port", Integer.toString(state.serverPort));
        properties.setProperty("online-mode", "false");
        properties.setProperty("spawn-protection", "0");
        properties.setProperty("view-distance", "3");
        properties.setProperty("simulation-distance", "3");
        properties.setProperty("max-players", "2");
        properties.setProperty("difficulty", "peaceful");
        properties.setProperty("gamemode", "creative");
        properties.setProperty("enable-command-block", "true");
        properties.setProperty("allow-nether", "false");
        properties.setProperty("generate-structures", "false");
        properties.setProperty("level-name", "ed_dev_world");
        properties.setProperty("level-type", "flat");
        properties.setProperty("motd", "ED Minecraft dev server");
        properties.setProperty("enable-query", "false");
        properties.setProperty("enable-rcon", "false");
        properties.setProperty("sync-chunk-writes", "false");

        try (var writer = Files.newBufferedWriter(serverRoot.resolve("server.properties"), StandardCharsets.UTF_8)) {
            properties.store(writer, "Managed by ED Minecraft Plugins");
        }
    }

    private void syncBuiltPluginArtifact(@NotNull Path pluginsDir) throws IOException {
        String basePathText = project.getBasePath();
        if (basePathText == null || basePathText.isBlank()) {
            return;
        }

        List<Path> candidates = new ArrayList<>();
        collectJarCandidates(Path.of(basePathText).resolve("build").resolve("libs"), candidates);
        collectJarCandidates(Path.of(basePathText).resolve("target"), candidates);

        Path newestJar = candidates.stream()
            .max(Comparator.comparing(this::lastModifiedOrEpoch))
            .orElse(null);

        if (newestJar == null) {
            appendLog("No built plugin JAR found in build/libs or target.");
            return;
        }

        Files.createDirectories(pluginsDir);
        Path destination = pluginsDir.resolve(newestJar.getFileName().toString());
        Files.copy(newestJar, destination, StandardCopyOption.REPLACE_EXISTING);
        appendLog("Synced plugin artifact: " + newestJar.getFileName());
    }

    private void collectJarCandidates(@NotNull Path root, @NotNull List<Path> candidates) throws IOException {
        if (!Files.isDirectory(root)) {
            return;
        }

        try (Stream<Path> paths = Files.walk(root, 3)) {
            paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                .filter(this::isPluginJarCandidate)
                .forEach(candidates::add);
        }
    }

    private boolean isPluginJarCandidate(@NotNull Path path) {
        String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return !fileName.contains("-sources")
            && !fileName.contains("-javadoc")
            && !fileName.contains("-plain")
            && !fileName.startsWith("original-");
    }

    private FileTime lastModifiedOrEpoch(@NotNull Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException ignored) {
            return FileTime.fromMillis(0);
        }
    }

    private void pipeServerOutput(@NotNull Process started) {
        worker.execute(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    appendLog("[server] " + line);
                    maybeReconnectClientWhenServerIsReady(line);
                }
            } catch (IOException exception) {
                if (started.isAlive()) {
                    LOG.warn(exception);
                    appendLog("Failed to read server output: " + exception.getMessage());
                }
            }
        });
    }

    private void maybeReconnectClientWhenServerIsReady(@NotNull String line) {
        if (!line.contains("Done (")) {
            return;
        }
        if (consumeClientReconnectRequest()) {
            appendLog("Server is ready. Reopening Minecraft client for automatic reconnect.");
            worker.execute(this::launchMinecraftClientSafely);
        }
    }

    private void scheduleClientReconnectFallback() {
        scheduler.schedule(() -> {
            if (consumeClientReconnectRequest()) {
                appendLog("Server ready message was not detected in time. Reopening Minecraft client anyway.");
                worker.execute(this::launchMinecraftClientSafely);
            }
        }, 12, TimeUnit.SECONDS);
    }

    private boolean consumeClientReconnectRequest() {
        synchronized (lock) {
            if (!reconnectClientWhenServerReady) {
                return false;
            }
            reconnectClientWhenServerReady = false;
            return true;
        }
    }

    private void watchProcessExit(@NotNull Process started) {
        worker.execute(() -> {
            try {
                int exitCode = started.waitFor();
                synchronized (lock) {
                    if (process == started) {
                        process = null;
                    }
                }
                appendLog("Server process exited with code " + exitCode + ".");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void pipeClientOutput(@NotNull Process started) {
        worker.execute(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    appendLog("[client] " + line);
                }
            } catch (IOException exception) {
                if (started.isAlive()) {
                    LOG.warn(exception);
                    appendLog("Failed to read client output: " + exception.getMessage());
                }
            }
        });
    }

    private void watchClientExit(@NotNull Process started) {
        worker.execute(() -> {
            try {
                int exitCode = started.waitFor();
                synchronized (lock) {
                    if (clientProcess == started) {
                        clientProcess = null;
                    }
                }
                appendLog("Minecraft client process exited with code " + exitCode + ".");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void deleteDirectoryIfExists(@NotNull Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }

        try (Stream<Path> paths = Files.walk(directory)) {
            List<Path> files = paths.sorted(Comparator.reverseOrder()).toList();
            for (Path path : files) {
                Files.deleteIfExists(path);
            }
        }
    }

    private String resolveJavaCommand() {
        String javaHome = System.getProperty("java.home");
        Path javaPath = Path.of(javaHome, "bin", isWindows() ? "java.exe" : "java");
        if (Files.isRegularFile(javaPath)) {
            return javaPath.toString();
        }
        return "java";
    }

    private String resolveMinecraftClientJavaCommand(@NotNull Path minecraftRoot, int requiredJavaMajor) {
        List<Path> candidates = new ArrayList<>();
        if (isWindows()) {
            if (requiredJavaMajor <= 8) {
                candidates.add(minecraftRoot.resolve(Path.of("runtime", "jre-legacy", "windows-x64", "jre-legacy", "bin", "java.exe")));
                candidates.add(minecraftRoot.resolve(Path.of("runtime", "jre-legacy", "windows-x86", "jre-legacy", "bin", "java.exe")));
                addJavaCandidate(candidates, System.getenv("JAVA_HOME_8"), "bin", "java.exe");
            } else {
                candidates.add(minecraftRoot.resolve(Path.of("runtime", "java-runtime-gamma", "windows-x64", "java-runtime-gamma", "bin", "java.exe")));
                candidates.add(minecraftRoot.resolve(Path.of("runtime", "java-runtime-delta", "windows-x64", "java-runtime-delta", "bin", "java.exe")));
                candidates.add(minecraftRoot.resolve(Path.of("runtime", "java-runtime-beta", "windows-x64", "java-runtime-beta", "bin", "java.exe")));
                addJavaCandidate(candidates, System.getenv("JAVA_HOME_" + requiredJavaMajor), "bin", "java.exe");
            }
            addJavaCandidate(candidates, System.getenv("ProgramFiles"), "Eclipse Adoptium", requiredJavaMajor);
            addJavaCandidate(candidates, System.getenv("ProgramFiles"), "Java", requiredJavaMajor);
            addJavaCandidate(candidates, System.getenv("ProgramFiles"), "Microsoft", requiredJavaMajor);
        }

        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                appendLog("Using Java runtime for Minecraft client: " + candidate);
                return candidate.toString();
            }
        }

        appendLog("Java " + requiredJavaMajor + " runtime was not auto-detected; using current IDE Java runtime.");
        return resolveJavaCommand();
    }

    private void addJavaCandidate(@NotNull List<Path> candidates, String root, String child, int requiredJavaMajor) {
        addJavaCandidate(candidates, root, child);
        if (root == null || root.isBlank()) {
            return;
        }

        Path base = Path.of(root, child);
        if (!Files.isDirectory(base)) {
            return;
        }

        String required = Integer.toString(requiredJavaMajor);
        try (Stream<Path> paths = Files.walk(base, 3)) {
            paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().equalsIgnoreCase("java.exe"))
                .filter(path -> path.toString().contains(required)
                    || (requiredJavaMajor >= 17 && path.toString().contains("21")))
                .forEach(candidates::add);
        } catch (IOException exception) {
            LOG.warn(exception);
        }
    }

    private void addJavaCandidate(@NotNull List<Path> candidates, String root, String... children) {
        if (root == null || root.isBlank()) {
            return;
        }

        Path base = Path.of(root, children);
        if (children.length > 0 && children[children.length - 1].equals("java.exe")) {
            candidates.add(base);
            return;
        }

        if (!Files.isDirectory(base)) {
            return;
        }

        try (Stream<Path> paths = Files.walk(base, 3)) {
            paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().equalsIgnoreCase("java.exe"))
                .filter(path -> path.toString().toLowerCase(Locale.ROOT).contains("8")
                    || path.toString().toLowerCase(Locale.ROOT).contains("jre-legacy"))
                .forEach(candidates::add);
        } catch (IOException exception) {
            LOG.warn(exception);
        }
    }

    private Path findGradleWrapper(@NotNull Path basePath) {
        Path windowsWrapper = basePath.resolve("gradlew.bat");
        if (isWindows() && Files.isRegularFile(windowsWrapper)) {
            return windowsWrapper;
        }

        Path unixWrapper = basePath.resolve("gradlew");
        if (Files.isRegularFile(unixWrapper)) {
            return unixWrapper;
        }

        if (Files.isRegularFile(windowsWrapper)) {
            return windowsWrapper;
        }
        return null;
    }

    private boolean hasGradleRunClient(@NotNull Path basePath) {
        if (!Files.isRegularFile(basePath.resolve("build.gradle")) && !Files.isRegularFile(basePath.resolve("build.gradle.kts"))) {
            return false;
        }

        try (Stream<Path> paths = Files.walk(basePath, 4)) {
            return paths
                .filter(Files::isRegularFile)
                .filter(this::isGradleConfigurationFile)
                .anyMatch(this::mentionsRunClientSupport);
        } catch (IOException exception) {
            LOG.warn(exception);
            return false;
        }
    }

    private boolean isGradleConfigurationFile(@NotNull Path path) {
        String fileName = path.getFileName().toString();
        return fileName.equals("build.gradle")
            || fileName.equals("build.gradle.kts")
            || fileName.equals("settings.gradle")
            || fileName.equals("settings.gradle.kts")
            || fileName.equals("gradle.properties");
    }

    private boolean mentionsRunClientSupport(@NotNull Path path) {
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            return content.contains("runclient")
                || content.contains("fabric-loom")
                || content.contains("architectury")
                || content.contains("net.minecraftforge.gradle")
                || content.contains("net.neoforged");
        } catch (IOException exception) {
            LOG.warn(exception);
            return false;
        }
    }

    private boolean isClientRunning() {
        synchronized (lock) {
            return clientProcess != null && clientProcess.isAlive();
        }
    }

    private void stopClientProcess() {
        synchronized (lock) {
            if (clientProcess != null && clientProcess.isAlive()) {
                clientProcess.destroy();
            }
            clientProcess = null;
        }
    }

    private boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    }

    private Path findMinecraftRoot() {
        List<Path> candidates = new ArrayList<>();
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            candidates.add(Path.of(appData, ".minecraft"));
        }

        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            candidates.add(Path.of(home, ".minecraft"));
            candidates.add(Path.of(home, "Library", "Application Support", "minecraft"));
        }

        return candidates.stream()
            .filter(Files::isDirectory)
            .findFirst()
            .orElse(null);
    }

    private Path getClientGameDir() {
        return getServerRoot().getParent().resolve("client");
    }

    private Path getClientNativesDir(@NotNull String version) {
        return getServerRoot().getParent().resolve("client-natives").resolve(version);
    }

    private boolean isLaunchableMinecraftVersion(@NotNull Path versionsRoot, @NotNull String version) {
        Path versionRoot = versionsRoot.resolve(version);
        return Files.isRegularFile(versionRoot.resolve(version + ".json"))
            && Files.isRegularFile(versionRoot.resolve(version + ".jar"));
    }

    private int compareMinecraftVersionsDescending(@NotNull String left, @NotNull String right) {
        List<Integer> leftParts = numericVersionParts(left);
        List<Integer> rightParts = numericVersionParts(right);
        int max = Math.max(leftParts.size(), rightParts.size());
        for (int index = 0; index < max; index++) {
            int leftPart = index < leftParts.size() ? leftParts.get(index) : 0;
            int rightPart = index < rightParts.size() ? rightParts.get(index) : 0;
            if (leftPart != rightPart) {
                return Integer.compare(rightPart, leftPart);
            }
        }
        return right.compareToIgnoreCase(left);
    }

    private List<Integer> numericVersionParts(@NotNull String version) {
        String[] rawParts = version.split("[^0-9]+");
        List<Integer> parts = new ArrayList<>();
        for (String rawPart : rawParts) {
            if (!rawPart.isBlank()) {
                try {
                    parts.add(Integer.parseInt(rawPart));
                } catch (NumberFormatException ignored) {
                    return List.of();
                }
            }
        }
        return parts;
    }

    private JsonObject readJsonObject(@NotNull Path path) throws IOException {
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private MinecraftRuntimeFiles collectMinecraftRuntimeFiles(@NotNull JsonObject version, @NotNull Path minecraftRoot, @NotNull Path versionJar) {
        List<String> classpath = new ArrayList<>();
        List<Path> nativeArchives = new ArrayList<>();
        List<Path> missingFiles = new ArrayList<>();
        JsonArray libraries = getArray(version, "libraries");

        for (JsonElement element : libraries) {
            JsonObject library = element.getAsJsonObject();
            if (!isLibraryAllowed(library)) {
                continue;
            }

            Path artifact = findLibraryArtifact(minecraftRoot, library);
            if (artifact != null) {
                if (Files.isRegularFile(artifact)) {
                    classpath.add(artifact.toString());
                } else {
                    missingFiles.add(artifact);
                }
            }

            Path nativeArchive = findNativeLibraryArtifact(minecraftRoot, library);
            if (nativeArchive != null) {
                if (Files.isRegularFile(nativeArchive)) {
                    nativeArchives.add(nativeArchive);
                } else {
                    missingFiles.add(nativeArchive);
                }
            }
        }

        if (Files.isRegularFile(versionJar)) {
            classpath.add(versionJar.toString());
        } else {
            missingFiles.add(versionJar);
        }

        return new MinecraftRuntimeFiles(classpath, nativeArchives, missingFiles);
    }

    private boolean isLibraryAllowed(@NotNull JsonObject library) {
        JsonArray rules = getArray(library, "rules");
        if (rules.isEmpty()) {
            return true;
        }

        boolean allowed = false;
        for (JsonElement element : rules) {
            JsonObject rule = element.getAsJsonObject();
            if (matchesRule(rule)) {
                allowed = "allow".equals(getString(rule, "action", ""));
            }
        }
        return allowed;
    }

    private boolean matchesRule(@NotNull JsonObject rule) {
        JsonObject os = getObject(rule, "os");
        if (os == null) {
            return true;
        }

        String osName = getString(os, "name", "");
        return osName.isBlank() || currentMinecraftOsName().equals(osName);
    }

    private Path findLibraryArtifact(@NotNull Path minecraftRoot, @NotNull JsonObject library) {
        JsonObject downloads = getObject(library, "downloads");
        JsonObject artifact = downloads == null ? null : getObject(downloads, "artifact");
        if (artifact != null) {
            String path = getString(artifact, "path", "");
            if (!path.isBlank()) {
                return minecraftRoot.resolve("libraries").resolve(path);
            }
        }

        if (getObject(library, "natives") != null) {
            return null;
        }

        String name = getString(library, "name", "");
        if (name.isBlank()) {
            return null;
        }
        return minecraftRoot.resolve("libraries").resolve(mavenLibraryPath(name, null));
    }

    private Path findNativeLibraryArtifact(@NotNull Path minecraftRoot, @NotNull JsonObject library) {
        JsonObject natives = getObject(library, "natives");
        if (natives == null) {
            return null;
        }

        String classifier = getString(natives, currentMinecraftOsName(), "");
        if (classifier.isBlank()) {
            return null;
        }
        classifier = classifier.replace("${arch}", is64Bit() ? "64" : "32");

        JsonObject downloads = getObject(library, "downloads");
        JsonObject classifiers = downloads == null ? null : getObject(downloads, "classifiers");
        JsonObject nativeArtifact = classifiers == null ? null : getObject(classifiers, classifier);
        if (nativeArtifact != null) {
            String path = getString(nativeArtifact, "path", "");
            if (!path.isBlank()) {
                return minecraftRoot.resolve("libraries").resolve(path);
            }
        }

        String name = getString(library, "name", "");
        if (name.isBlank()) {
            return null;
        }
        return minecraftRoot.resolve("libraries").resolve(mavenLibraryPath(name, classifier));
    }

    private Path mavenLibraryPath(@NotNull String name, String classifier) {
        String[] parts = name.split(":");
        if (parts.length < 3) {
            return Path.of(name.replace(':', File.separatorChar));
        }

        String group = parts[0].replace('.', File.separatorChar);
        String artifact = parts[1];
        String version = parts[2];
        String fileName = artifact + "-" + version + (classifier == null ? "" : "-" + classifier) + ".jar";
        return Path.of(group, artifact, version, fileName);
    }

    private void extractNativeArchives(@NotNull List<Path> nativeArchives, @NotNull Path nativesDir) throws IOException {
        deleteDirectoryIfExists(nativesDir);
        Files.createDirectories(nativesDir);

        HashSet<Path> extracted = new HashSet<>();
        for (Path archive : nativeArchives) {
            try (ZipInputStream input = new ZipInputStream(Files.newInputStream(archive))) {
                ZipEntry entry;
                while ((entry = input.getNextEntry()) != null) {
                    if (entry.isDirectory() || entry.getName().startsWith("META-INF/")) {
                        continue;
                    }

                    Path target = nativesDir.resolve(entry.getName()).normalize();
                    if (!target.startsWith(nativesDir)) {
                        continue;
                    }

                    Files.createDirectories(target.getParent());
                    if (extracted.add(target)) {
                        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private List<String> buildMinecraftGameArguments(
        @NotNull JsonObject version,
        @NotNull Path minecraftRoot,
        @NotNull Path gameDir,
        @NotNull Path assetsRoot,
        @NotNull String assetIndex,
        @NotNull String clientVersion
    ) {
        Map<String, String> replacements = new HashMap<>();
        replacements.put("auth_player_name", DEV_CLIENT_USERNAME);
        replacements.put("version_name", clientVersion);
        replacements.put("game_directory", gameDir.toString());
        replacements.put("assets_root", assetsRoot.toString());
        replacements.put("assets_index_name", assetIndex);
        replacements.put("auth_uuid", offlineUuid(DEV_CLIENT_USERNAME));
        replacements.put("auth_access_token", "0");
        replacements.put("user_properties", "{}");
        replacements.put("user_type", "legacy");
        replacements.put("launcher_name", "EDMinecraftPlugins");
        replacements.put("launcher_version", "0.1.0");
        replacements.put("classpath", "");
        replacements.put("natives_directory", getClientNativesDir(clientVersion).toString());
        replacements.put("primary_jar", minecraftRoot.resolve("versions").resolve(clientVersion).resolve(clientVersion + ".jar").toString());

        List<String> arguments = new ArrayList<>();
        String legacyArguments = getString(version, "minecraftArguments", "");
        if (!legacyArguments.isBlank()) {
            for (String argument : legacyArguments.split(" ")) {
                if (!argument.isBlank()) {
                    arguments.add(replaceMinecraftTokens(argument, replacements));
                }
            }
            return arguments;
        }

        JsonObject argumentsObject = getObject(version, "arguments");
        JsonArray gameArguments = argumentsObject == null ? new JsonArray() : getArray(argumentsObject, "game");
        for (JsonElement element : gameArguments) {
            if (element.isJsonPrimitive()) {
                arguments.add(replaceMinecraftTokens(element.getAsString(), replacements));
            } else if (element.isJsonObject() && isArgumentRuleAllowed(element.getAsJsonObject())) {
                JsonElement value = element.getAsJsonObject().get("value");
                if (value != null && value.isJsonArray()) {
                    for (JsonElement valueElement : value.getAsJsonArray()) {
                        arguments.add(replaceMinecraftTokens(valueElement.getAsString(), replacements));
                    }
                } else if (value != null && value.isJsonPrimitive()) {
                    arguments.add(replaceMinecraftTokens(value.getAsString(), replacements));
                }
            }
        }
        return arguments;
    }

    private boolean isArgumentRuleAllowed(@NotNull JsonObject argument) {
        JsonArray rules = getArray(argument, "rules");
        if (rules.isEmpty()) {
            return true;
        }

        boolean allowed = false;
        for (JsonElement element : rules) {
            JsonObject rule = element.getAsJsonObject();
            if (matchesRule(rule)) {
                allowed = "allow".equals(getString(rule, "action", ""));
            }
        }
        return allowed;
    }

    private String replaceMinecraftTokens(@NotNull String value, @NotNull Map<String, String> replacements) {
        String result = value;
        for (Map.Entry<String, String> replacement : replacements.entrySet()) {
            result = result.replace("${" + replacement.getKey() + "}", replacement.getValue());
        }
        return result;
    }

    private String offlineUuid(@NotNull String username) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8))
            .toString()
            .replace("-", "");
    }

    private String currentMinecraftOsName() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "windows";
        }
        if (os.contains("mac")) {
            return "osx";
        }
        return "linux";
    }

    private boolean is64Bit() {
        return System.getProperty("os.arch").contains("64");
    }

    private int getRequiredJavaMajor(@NotNull JsonObject version) {
        JsonObject javaVersion = getObject(version, "javaVersion");
        if (javaVersion == null) {
            return 8;
        }
        return getInt(javaVersion, "majorVersion", 8);
    }

    private String getRequiredString(@NotNull JsonObject object, @NotNull String key, @NotNull Path source) throws IOException {
        String value = getString(object, key, "");
        if (value.isBlank()) {
            throw new IOException("Missing '" + key + "' in " + source);
        }
        return value;
    }

    private String getString(@NotNull JsonObject object, @NotNull String key, @NotNull String defaultValue) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : defaultValue;
    }

    private JsonObject getObject(@NotNull JsonObject object, @NotNull String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private JsonArray getArray(@NotNull JsonObject object, @NotNull String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private int getInt(@NotNull JsonObject object, @NotNull String key, int defaultValue) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsInt() : defaultValue;
    }

    private String selectedMinecraftVersion() {
        String version = settings().minecraftVersion;
        if (version == null || version.isBlank()) {
            return DEFAULT_CLIENT_VERSION;
        }
        return version;
    }

    private MinecraftDevSettings.SettingsState settings() {
        MinecraftDevSettings.SettingsState state = MinecraftDevSettings.getInstance(project).getState();
        return state == null ? new MinecraftDevSettings.SettingsState() : state;
    }

    private boolean isRunningLocked() {
        return process != null && process.isAlive();
    }

    private void appendLog(@NotNull String message) {
        String line = "[" + LocalTime.now().format(LOG_TIME) + "] " + message;
        for (Consumer<String> listener : logListeners) {
            listener.accept(line);
        }
    }

    private record MinecraftRuntimeFiles(List<String> classpath, List<Path> nativeArchives, List<Path> missingFiles) {
    }
}
