package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fully functional `llama.cpp` + Cloud AI Suite backend engine:
 * <ul>
 *   <li>Installs or builds {@code llama-server} &amp; {@code llama-cli} natively inside Termux.</li>
 *   <li>Starts, stops, and health-checks {@code llama-server} with any user-selected {@code .gguf} file.</li>
 *   <li>Scans {@code ~/models} &amp; {@code /sdcard/Download}, imports arbitrary {@code .gguf} files via
 *       Android SAF, and downloads curated GGUF models with progress callbacks.</li>
 *   <li>Streams OpenAI-compatible {@code /v1/chat/completions} SSE responses from BOTH local
 *       {@code llama.cpp} and configured Cloud AI modules.</li>
 * </ul>
 */
public final class StudioLlamaBackend {

    private static final String LOG_TAG = "StudioLlamaBackend";

    public static final class ChatMessage {
        @NonNull public final String role; // "user" or "assistant"
        @NonNull public String content;

        public ChatMessage(@NonNull String role, @NonNull String content) {
            this.role = role;
            this.content = content;
        }
    }

    public interface StreamCallback {
        void onToken(@NonNull String delta, @NonNull String fullSoFar);
        void onComplete(@NonNull String fullResponse);
        void onError(@NonNull String errorMessage);
    }

    public interface ProgressCallback {
        void onProgress(@NonNull String statusText, int percent);
        void onFinished(boolean success, @NonNull String message);
    }

    public interface QuickCallback {
        void onResult(@Nullable String responseText, @Nullable String error);
    }

    public static final class DetectedLocalServer {
        @NonNull public final String presetId;
        @NonNull public final String label;
        @NonNull public final String baseUrl;
        @NonNull public final List<String> models;

        public DetectedLocalServer(@NonNull String presetId, @NonNull String label,
                                   @NonNull String baseUrl, @NonNull List<String> models) {
            this.presetId = presetId;
            this.label = label;
            this.baseUrl = baseUrl;
            this.models = models;
        }
    }

    public interface LocalServersCallback {
        void onServersDetected(@NonNull List<DetectedLocalServer> servers);
    }

    public interface ModelsListCallback {
        void onModelsFetched(@NonNull List<String> models, @Nullable String error);
    }

    private static volatile StudioLlamaBackend sInstance;
    private final ExecutorService mExecutor = createBoundedDaemonPool();

    private static ExecutorService createBoundedDaemonPool() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
            2, 6, 45L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, "StudioLlamaWorker");
                t.setDaemon(true);
                return t;
            });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    @Nullable private final Handler mMain = initMainHandlerSafe();

    @Nullable
    private static Handler initMainHandlerSafe() {
        try {
            Looper looper = Looper.getMainLooper();
            return looper != null ? new Handler(looper) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void postMain(@NonNull Runnable task) {
        if (mMain != null) {
            mMain.post(task);
        } else {
            task.run();
        }
    }
    private final AtomicBoolean mInstalling = new AtomicBoolean(false);
    private final AtomicBoolean mDownloading = new AtomicBoolean(false);
    private volatile @Nullable Process mLlamaProcess;
    private volatile @Nullable String mLoadedModelPath;
    private volatile @Nullable HttpURLConnection mActiveChatConn;
    private volatile @Nullable Thread mActiveChatThread;
    private final java.util.concurrent.atomic.AtomicLong mActiveRequestSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private volatile long mCancelledUpToSeq = 0L;
    private final AtomicBoolean mChatInFlight = new AtomicBoolean(false);

    private StudioLlamaBackend() {}

    @NonNull
    public static StudioLlamaBackend getInstance() {
        if (sInstance == null) {
            synchronized (StudioLlamaBackend.class) {
                if (sInstance == null) sInstance = new StudioLlamaBackend();
            }
        }
        return sInstance;
    }

    public boolean isInstalling() {
        return mInstalling.get();
    }

    public boolean isDownloading() {
        return mDownloading.get();
    }

    @Nullable
    public String getLoadedModelPath() {
        return mLoadedModelPath;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Local GGUF Discovery & Import                                                        */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    public static List<File> listAvailableGgufFiles() {
        List<File> found = new ArrayList<>();
        File[] roots = new File[] {
            StudioAiConfig.getModelsDir(),
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH),
            new File("/sdcard/Download"),
            new File("/sdcard/Models")
        };
        for (File dir : roots) {
            if (!dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".gguf") && f.length() > 1024 * 1024) {
                    boolean dup = false;
                    for (File existing : found) {
                        if (existing.getAbsolutePath().equals(f.getAbsolutePath())) { dup = true; break; }
                    }
                    if (!dup) found.add(f);
                }
            }
        }
        Collections.sort(found, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return found;
    }

    /**
     * Permanently deletes a `.gguf` AI model from BOTH the file system (including any `.part` file)
     * and active loading options. Stops `llama-server` first if the deleted model is currently loaded.
     */
    public void deleteModelFile(@NonNull Context context, @NonNull File modelFile, @NonNull ProgressCallback cb) {
        mExecutor.execute(() -> {
            try {
                String targetPath = modelFile.getAbsolutePath();
                String activePath = StudioAiConfig.getActiveGgufPath(context);
                boolean wasActive = targetPath.equals(activePath) || targetPath.equals(mLoadedModelPath);
                if (wasActive) {
                    postMain(() -> cb.onProgress("Stopping LLama server to release model…", 25));
                    stopLocalServer();
                }

                boolean deletedMain = !modelFile.exists() || modelFile.delete();
                File partFile = new File(targetPath + ".part");
                if (partFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                }
                if (!deletedMain && modelFile.exists()) {
                    postMain(() -> cb.onFinished(false, "Could not delete " + modelFile.getName() + " (check storage permissions)"));
                    return;
                }

                // Update loading options: point activeGgufPath to next remaining GGUF or clear it
                if (wasActive || targetPath.equals(StudioAiConfig.getActiveGgufPath(context))) {
                    List<File> remaining = listAvailableGgufFiles();
                    if (!remaining.isEmpty()) {
                        StudioAiConfig.setActiveGgufPath(context, remaining.get(0).getAbsolutePath());
                    } else {
                        StudioAiConfig.setActiveGgufPath(context, "");
                    }
                }
                postMain(() -> cb.onFinished(true, "Deleted " + modelFile.getName() + " from storage & options"));
            } catch (Throwable t) {
                postMain(() -> cb.onFinished(false, "Delete failed: " + t.getMessage()));
            }
        });
    }

    /** Immediately interrupts any active streaming chat request (or local model boot wait). */
    public void cancelActiveRequest() {
        mCancelledUpToSeq = mActiveRequestSeq.get();
        mChatInFlight.set(false);
        HttpURLConnection conn = mActiveChatConn;
        mActiveChatConn = null;
        Thread t = mActiveChatThread;
        mActiveChatThread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
        if (conn != null) {
            mExecutor.execute(() -> {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            });
        }
    }

    public boolean isChatRequestInFlight() {
        return mChatInFlight.get();
    }

    public boolean isRequestCancelled(long requestSeq) {
        return requestSeq <= mCancelledUpToSeq;
    }

    /** Allocates a fresh request sequence ID (package-visible for unit testing cancellation). */
    long allocateRequestSeq() {
        return mActiveRequestSeq.incrementAndGet();
    }

    /** Copies any user-picked SAF `.gguf` document into `~/models/` (validating GGUF magic bytes) and marks it active. */
    public void importGgufFromUri(@NonNull Context context, @NonNull Uri uri, @NonNull String displayName,
                                  @NonNull ProgressCallback cb) {
        mExecutor.execute(() -> {
            String safeName = displayName.replaceAll("[^A-Za-z0-9._-]", "_");
            if (safeName.isEmpty() || "document".equalsIgnoreCase(safeName)) {
                safeName = "imported_model_" + (System.currentTimeMillis() / 1000L) + ".gguf";
            }
            if (!safeName.toLowerCase(Locale.ROOT).endsWith(".gguf")) safeName += ".gguf";
            File modelsDir = StudioAiConfig.getModelsDir();
            //noinspection ResultOfMethodCallIgnored
            modelsDir.mkdirs();
            File dest = new File(modelsDir, safeName);
            File tmp = new File(modelsDir, safeName + ".part");
            try (InputStream is = context.getContentResolver().openInputStream(uri);
                 FileOutputStream fos = new FileOutputStream(tmp, false)) {
                if (is == null) throw new IllegalStateException("Cannot open selected GGUF file");
                byte[] buf = new byte[65_536];
                int firstRead = is.read(buf);
                if (firstRead < 4) {
                    throw new IllegalStateException("Selected file is empty or too small to be a GGUF model");
                }
                // Validate GGUF magic header: 'G' 'G' 'U' 'F' (0x47 0x47 0x55 0x46)
                boolean validMagic = (buf[0] == 'G' && buf[1] == 'G' && buf[2] == 'U' && buf[3] == 'F');
                if (!validMagic) {
                    throw new IllegalStateException("Not a valid GGUF model file (missing GGUF header)");
                }
                fos.write(buf, 0, firstRead);
                long total = firstRead;
                int n;
                long lastReport = 0;
                while ((n = is.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    total += n;
                    long now = System.currentTimeMillis();
                    if (now - lastReport > 350) {
                        lastReport = now;
                        final long mb = total / (1024 * 1024);
                        postMain(() -> cb.onProgress("Importing " + dest.getName() + " (" + mb + " MB)…", -1));
                    }
                }
                fos.flush();
                if (dest.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                }
                if (!tmp.renameTo(dest)) {
                    throw new IllegalStateException("Failed finalizing imported GGUF file");
                }
                StudioAiConfig.setActiveGgufPath(context, dest.getAbsolutePath());
                StudioAiConfig.setBackendMode(context, StudioAiConfig.BACKEND_LOCAL_LLAMA);
                postMain(() -> cb.onFinished(true, "Imported & selected " + dest.getName()));
            } catch (Throwable t) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                postMain(() -> cb.onFinished(false, "Import failed: " + t.getMessage()));
            }
        });
    }

    /** Downloads a curated GGUF model straight into `~/models/` with multi-hop redirects and `.part` resume. */
    public void downloadCatalogModel(@NonNull Context context, @NonNull StudioAiConfig.CatalogModel model,
                                     @NonNull ProgressCallback cb) {
        if (!mDownloading.compareAndSet(false, true)) {
            postMain(() -> cb.onFinished(false, "A model download is already in progress"));
            return;
        }
        mExecutor.execute(() -> {
            File modelsDir = StudioAiConfig.getModelsDir();
            //noinspection ResultOfMethodCallIgnored
            modelsDir.mkdirs();
            File dest = new File(modelsDir, model.fileName);
            File tmp = new File(modelsDir, model.fileName + ".part");
            HttpURLConnection conn = null;
            try {
                postMain(() -> cb.onProgress("Connecting to Hugging Face for " + model.displayName + "…", 0));
                long existingBytes = (tmp.isFile() && tmp.length() > 0) ? tmp.length() : 0L;
                String currentUrl = model.downloadUrl;
                int status = -1;
                for (int hop = 0; hop < 8; hop++) {
                    if (conn != null) conn.disconnect();
                    conn = openConnectionRespectingProxy(context, currentUrl, 20_000, 60_000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "Termux-Studio-AI/1.0");
                    if (existingBytes > 0) {
                        conn.setRequestProperty("Range", "bytes=" + existingBytes + "-");
                    }
                    status = conn.getResponseCode();
                    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.trim().isEmpty()) {
                            throw new IllegalStateException("Redirect missing Location");
                        }
                        URL base = new URL(currentUrl);
                        currentUrl = new URL(base, loc).toString();
                        continue;
                    }
                    break;
                }

                boolean append = false;
                if (status == 206 && existingBytes > 0) {
                    append = true;
                } else if (status == 200) {
                    existingBytes = 0L;
                    append = false;
                } else if (status == 416 && existingBytes > 0) {
                    // Already completely downloaded in .part
                    append = true;
                } else {
                    throw new IllegalStateException("HTTP " + status);
                }

                if (status != 416) {
                    long remainingLen = conn.getContentLengthLong();
                    long totalExpected = remainingLen > 0 ? (existingBytes + remainingLen) : -1L;
                    try (InputStream is = conn.getInputStream();
                         FileOutputStream fos = new FileOutputStream(tmp, append)) {
                        byte[] buf = new byte[65_536];
                        long read = existingBytes;
                        int n;
                        long lastUi = 0;
                        while ((n = is.read(buf)) != -1) {
                            fos.write(buf, 0, n);
                            read += n;
                            long now = System.currentTimeMillis();
                            if (now - lastUi > 300) {
                                lastUi = now;
                                final int pct = totalExpected > 0 ? (int) Math.min(100, (read * 100L) / totalExpected) : -1;
                                final long mb = read / (1024 * 1024);
                                final long totalMb = totalExpected > 0 ? totalExpected / (1024 * 1024) : 0;
                                String label = totalMb > 0
                                    ? "Downloading " + model.fileName + " (" + mb + "/" + totalMb + " MB · " + pct + "%)"
                                    : "Downloading " + model.fileName + " (" + mb + " MB)…";
                                postMain(() -> cb.onProgress(label, pct));
                            }
                        }
                        fos.flush();
                    }
                }

                if (dest.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                }
                if (!tmp.renameTo(dest)) throw new IllegalStateException("Could not save GGUF model file");
                StudioAiConfig.setActiveGgufPath(context, dest.getAbsolutePath());
                StudioAiConfig.setBackendMode(context, StudioAiConfig.BACKEND_LOCAL_LLAMA);
                postMain(() -> cb.onFinished(true, "Downloaded & selected " + model.displayName));
            } catch (Throwable t) {
                postMain(() -> cb.onFinished(false, "Download failed: " + t.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
                mDownloading.set(false);
            }
        });
    }

    /** Downloads any direct `.gguf` URL (Hugging Face, LAN mirror, etc.) straight into `~/models/`. */
    public void downloadCustomGgufUrl(@NonNull Context context, @NonNull String rawUrl,
                                      @NonNull ProgressCallback cb) {
        String url = rawUrl.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            postMain(() -> cb.onFinished(false, "URL must start with http:// or https://"));
            return;
        }
        String fileName = "custom_model_" + (System.currentTimeMillis() / 1000L) + ".gguf";
        try {
            String path = new URL(url).getPath();
            if (path != null) {
                int slash = path.lastIndexOf('/');
                String tail = slash >= 0 ? path.substring(slash + 1) : path;
                tail = tail.replaceAll("[^A-Za-z0-9._-]", "_");
                if (!tail.isEmpty()) {
                    if (!tail.toLowerCase(Locale.ROOT).endsWith(".gguf")) tail += ".gguf";
                    fileName = tail;
                }
            }
        } catch (Throwable ignored) {}
        StudioAiConfig.CatalogModel synthetic = new StudioAiConfig.CatalogModel(
            fileName, fileName, "", url, "Direct GGUF download"
        );
        downloadCatalogModel(context, synthetic, cb);
    }

    /**
     * Probes common local AI server ports (Ollama :11434, LM Studio :1234, external llama-server :8080,
     * KoboldCpp :5001, vLLM/LocalAI :8000, Jan :1337) and returns any live endpoints + their models.
     */
    public void detectLocalAiServers(@NonNull Context context, @NonNull LocalServersCallback cb) {
        mExecutor.execute(() -> {
            List<DetectedLocalServer> found = new ArrayList<>();
            for (StudioAiConfig.LocalServerPreset preset : StudioAiConfig.LOCAL_SERVER_PRESETS) {
                if (preset.defaultPort <= 0) continue;
                List<String> models = probeEndpointModelsSync(context, preset.baseUrl, "", true, 700);
                if (models != null) {
                    found.add(new DetectedLocalServer(preset.id, preset.label, preset.baseUrl, models));
                }
            }
            postMain(() -> cb.onServersDetected(found));
        });
    }

    /** Fetches live model IDs from any OpenAI-compatible (`/v1/models`) or Ollama (`/api/tags`) endpoint. */
    public void fetchAvailableModels(@NonNull Context context, @NonNull String rawBaseUrl,
                                     @Nullable String apiKey, boolean isLocal,
                                     @NonNull ModelsListCallback cb) {
        mExecutor.execute(() -> {
            String baseUrl = StudioAiConfig.normalizeOpenAiBaseUrl(rawBaseUrl);
            String key = apiKey != null ? apiKey.trim() : "";
            List<String> models = probeEndpointModelsSync(context, baseUrl, key, isLocal || StudioAiConfig.isPrivateOrLocalUrl(baseUrl), 6_000);
            if (models == null) {
                postMain(() -> cb.onModelsFetched(Collections.emptyList(), "Could not reach model list endpoint at " + baseUrl));
            } else {
                postMain(() -> cb.onModelsFetched(models, null));
            }
        });
    }

    /**
     * Pure JSON parser supporting both OpenAI {@code {"data":[{"id":"..."}]}} and Ollama
     * {@code {"models":[{"name":"..."}]}} responses.
     */
    @NonNull
    public static List<String> parseModelIdsFromJson(@Nullable String jsonBody) {
        List<String> ids = new ArrayList<>();
        if (jsonBody == null || jsonBody.trim().isEmpty()) return ids;
        try {
            JSONObject root = new JSONObject(jsonBody);
            JSONArray data = root.optJSONArray("data");
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    JSONObject item = data.optJSONObject(i);
                    if (item == null) continue;
                    String id = item.optString("id", "").trim();
                    if (!id.isEmpty() && !ids.contains(id)) ids.add(id);
                }
            }
            JSONArray models = root.optJSONArray("models");
            if (models != null) {
                for (int i = 0; i < models.length(); i++) {
                    JSONObject item = models.optJSONObject(i);
                    if (item == null) continue;
                    String id = item.optString("name", item.optString("model", "")).trim();
                    if (!id.isEmpty() && !ids.contains(id)) ids.add(id);
                }
            }
        } catch (Throwable ignored) {}
        // Lightweight fallback when org.json is stubbed (local JVM unit tests) or slightly non-standard
        if (ids.isEmpty()) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"(?:id|name)\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(jsonBody);
            while (m.find()) {
                String candidate = m.group(1);
                if (candidate != null) {
                    candidate = candidate.trim();
                    if (!candidate.isEmpty() && !"list".equalsIgnoreCase(candidate) && !ids.contains(candidate)) {
                        ids.add(candidate);
                    }
                }
            }
        }
        Collections.sort(ids, String::compareToIgnoreCase);
        return ids;
    }

    @Nullable
    private List<String> probeEndpointModelsSync(@NonNull Context context, @NonNull String baseUrl,
                                                 @NonNull String apiKey, boolean bypassProxy,
                                                 int timeoutMs) {
        String cleanBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        List<String> candidates = new ArrayList<>();
        candidates.add(cleanBase + "/models");
        if (cleanBase.endsWith("/v1")) {
            String rootOrigin = cleanBase.substring(0, cleanBase.length() - 3);
            candidates.add(rootOrigin + "/api/tags");
            candidates.add(rootOrigin + "/health");
        }
        for (String url : candidates) {
            HttpURLConnection conn = null;
            try {
                conn = bypassProxy
                    ? (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY)
                    : openConnectionRespectingProxy(context, url, timeoutMs, timeoutMs);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestProperty("Accept", "application/json");
                if (!apiKey.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                }
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    String body = readStreamAllLarge(conn.getInputStream());
                    List<String> parsed = parseModelIdsFromJson(body);
                    if (!parsed.isEmpty() || url.endsWith("/models") || url.endsWith("/api/tags")) {
                        return parsed;
                    }
                    // /health returned 200 (server alive even if model list empty)
                    return Collections.emptyList();
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Native llama.cpp Plugin Installer & Server Manager                                   */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Installs the `llama.cpp` plugin into `$PREFIX/bin/llama-server` &amp; `$PREFIX/bin/llama-cli`:
     * tries Termux's prebuilt `llama-cpp` package first, then falls back cleanly to compiling
     * `ggml-org/llama.cpp` natively with ARM64 NEON + OpenMP optimizations.
     */
    public void installLlamaCppPlugin(@NonNull Context context, @NonNull ProgressCallback cb) {
        if (!mInstalling.compareAndSet(false, true)) {
            postMain(() -> cb.onFinished(false, "LLama installation is already running"));
            return;
        }
        mExecutor.execute(() -> {
            try {
                postMain(() -> cb.onProgress("Installing LLama AI Suite Plugin…", 10));
                String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
                String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
                String script =
                    "set -e\n"
                    + "export PREFIX='" + prefix + "'\n"
                    + "export HOME='" + home + "'\n"
                    + "export PATH=\"$PREFIX/bin:$PATH\"\n"
                    + "export DEBIAN_FRONTEND=noninteractive\n"
                    + "mkdir -p \"$HOME/models\"\n"
                    + "if [ -x \"$PREFIX/bin/llama-server\" ] && \"$PREFIX/bin/llama-server\" --version >/dev/null 2>&1; then\n"
                    + "  echo 'ALREADY_INSTALLED'\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "echo '[1/3] Installing prebuilt LLama engine from Termux repos...'\n"
                    + "apt-get install -y --no-install-recommends -o Dpkg::Options::=\"--force-confold\" llama-cpp 2>&1 || true\n"
                    + "if [ -x \"$PREFIX/bin/llama-server\" ] && \"$PREFIX/bin/llama-server\" --version >/dev/null 2>&1; then\n"
                    + "  echo 'INSTALLED_FROM_APT'\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "apt-get update -y >/dev/null 2>&1 || true\n"
                    + "apt-get install -y --no-install-recommends -o Dpkg::Options::=\"--force-confold\" llama-cpp 2>&1 || true\n"
                    + "if [ -x \"$PREFIX/bin/llama-server\" ] && \"$PREFIX/bin/llama-server\" --version >/dev/null 2>&1; then\n"
                    + "  echo 'INSTALLED_FROM_APT_UPDATED'\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "pkg install -y llama-cpp 2>&1 || true\n"
                    + "if [ -x \"$PREFIX/bin/llama-server\" ] && \"$PREFIX/bin/llama-server\" --version >/dev/null 2>&1; then\n"
                    + "  echo 'INSTALLED_FROM_PKG'\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "ARCH=\"$(uname -m 2>/dev/null || echo native)\"\n"
                    + "echo \"[2/3] Installing $ARCH build toolchain (cmake, clang, git, ninja)...\"\n"
                    + "apt-get install -y --no-install-recommends -o Dpkg::Options::=\"--force-confold\" git cmake clang make ninja libandroid-spawn libcurl openssl >/dev/null 2>&1 || true\n"
                    + "echo \"[3/3] Building LLama engine natively for $ARCH...\"\n"
                    + "BUILD_DIR=\"$HOME/.cache/studio-llama-cpp\"\n"
                    + "rm -rf \"$BUILD_DIR\"\n"
                    + "git clone --depth 1 https://github.com/ggml-org/llama.cpp.git \"$BUILD_DIR\"\n"
                    + "cd \"$BUILD_DIR\"\n"
                    + "cmake -B build -G Ninja \\\n"
                    + "  -DCMAKE_BUILD_TYPE=Release \\\n"
                    + "  -DGGML_NATIVE=OFF \\\n"
                    + "  -DLLAMA_CURL=OFF \\\n"
                    + "  -DBUILD_SHARED_LIBS=OFF \\\n"
                    + "  -DLLAMA_BUILD_TESTS=OFF \\\n"
                    + "  -DLLAMA_BUILD_EXAMPLES=OFF\n"
                    + "cmake --build build --target llama-server llama-cli -j\"$(nproc)\"\n"
                    + "cp -f build/bin/llama-server \"$PREFIX/bin/llama-server\"\n"
                    + "cp -f build/bin/llama-cli \"$PREFIX/bin/llama-cli\"\n"
                    + "chmod 755 \"$PREFIX/bin/llama-server\" \"$PREFIX/bin/llama-cli\"\n"
                    + "rm -rf \"$BUILD_DIR\"\n"
                    + "echo 'BUILT_SUCCESSFULLY'\n";

                ProcessBuilder pb = buildTermuxProcess(context, Arrays.asList(prefix + "/bin/bash", "-lc", script));
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String lastLine = "";
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) {
                            lastLine = trimmed;
                            final String msg = trimmed.length() > 96 ? trimmed.substring(0, 96) + "…" : trimmed;
                            postMain(() -> cb.onProgress(msg, -1));
                        }
                    }
                }
                int code = p.waitFor();
                boolean ok = code == 0 && StudioAiConfig.isLlamaBinaryInstalled();
                if (ok) {
                    StudioAiConfig.setPluginInstalled(context, true);
                    postMain(() -> cb.onFinished(true, "LLama AI Suite Plugin installed successfully!"));
                } else {
                    String err = "LLama install exited " + code + (lastLine.isEmpty() ? "" : ": " + lastLine);
                    StudioErrorLogManager.getInstance(context).record(
                        StudioErrorLogManager.Severity.MAJOR, "AI Suite", err);
                    postMain(() -> cb.onFinished(false, err));
                }
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "LLama install failed: " + t.getMessage());
                postMain(() -> cb.onFinished(false, "Install error: " + t.getMessage()));
            } finally {
                mInstalling.set(false);
            }
        });
    }

    public void uninstallPlugin(@NonNull Context context) {
        stopLocalServer();
        StudioAiConfig.setPluginInstalled(context, false);
    }

    public boolean isLocalServerHealthy() {
        return probeLocalServerStatus() == 200;
    }

    /** Returns HTTP status code from `/health` (200 ready, 503 loading, -1 unreachable). */
    public int probeLocalServerStatus() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(StudioAiConfig.LLAMA_LOCAL_BASE_URL + "/health").openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(450);
            conn.setReadTimeout(450);
            return conn.getResponseCode();
        } catch (Throwable ignored) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** If a llama-server survived an app restart, sync {@link #mLoadedModelPath} from `/v1/models`. */
    public void syncRunningServerIfNeeded(@NonNull Context context) {
        if (mLoadedModelPath != null || !isLocalServerHealthy()) return;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(StudioAiConfig.LLAMA_LOCAL_BASE_URL + "/v1/models").openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(600);
            conn.setReadTimeout(600);
            if (conn.getResponseCode() == 200) {
                String body = readStreamAll(conn.getInputStream());
                JSONObject json = new JSONObject(body);
                JSONArray data = json.optJSONArray("data");
                if (data != null && data.length() > 0) {
                    String modelId = data.getJSONObject(0).optString("id", "");
                    if (!modelId.isEmpty()) {
                        File direct = new File(modelId);
                        if (direct.isFile()) {
                            mLoadedModelPath = direct.getAbsolutePath();
                            return;
                        }
                        for (File f : listAvailableGgufFiles()) {
                            if (f.getName().equalsIgnoreCase(modelId) || modelId.endsWith(f.getName())) {
                                mLoadedModelPath = f.getAbsolutePath();
                                return;
                            }
                        }
                        String active = StudioAiConfig.getActiveGgufPath(context);
                        if (!active.isEmpty() && new File(active).isFile()) {
                            mLoadedModelPath = active;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public synchronized void stopLocalServer() {
        Process old = mLlamaProcess;
        mLlamaProcess = null;
        if (old != null) {
            try {
                old.destroy();
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    old.waitFor(1, java.util.concurrent.TimeUnit.SECONDS);
                    if (old.isAlive()) old.destroyForcibly();
                } else {
                    Thread.sleep(200L);
                }
            } catch (Throwable ignored) {}
        }
        mLoadedModelPath = null;
        try {
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            Process p = new ProcessBuilder(prefix + "/bin/pkill", "-f", "llama-server.*--port " + StudioAiConfig.LLAMA_SERVER_PORT)
                .start();
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            } else {
                p.waitFor();
            }
            Thread.sleep(150L);
        } catch (Throwable ignored) {}
    }

    /** Starts `llama-server` with the specified GGUF file and polls `/health` until ready. */
    public void startLocalServer(@NonNull Context context, @NonNull String ggufPath, @NonNull ProgressCallback cb) {
        mExecutor.execute(() -> {
            File modelFile = new File(ggufPath);
            if (!modelFile.isFile()) {
                postMain(() -> cb.onFinished(false, "GGUF model file not found: " + ggufPath));
                return;
            }
            File serverBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/llama-server");
            if (!serverBin.isFile() || !serverBin.canExecute()) {
                postMain(() -> cb.onFinished(false, "LLama engine is not installed yet — tap Install LLama first"));
                return;
            }

            syncRunningServerIfNeeded(context);
            if (isLocalServerHealthy() && ggufPath.equals(mLoadedModelPath)) {
                postMain(() -> cb.onFinished(true, "LLama already running with " + modelFile.getName()));
                return;
            }

            stopLocalServer();
            postMain(() -> cb.onProgress("Loading " + modelFile.getName() + " into LLama…", 20));

            try {
                int ctx = StudioAiConfig.getLlamaContextSize(context);
                int threads = StudioAiConfig.getLlamaThreads(context);
                int gpuLayers = StudioAiConfig.getLlamaGpuLayers(context);
                // Omit deprecated `--no-ui` (renamed to `--no-webui` in newer llama.cpp builds)
                List<String> cmd = new ArrayList<>(Arrays.asList(
                    serverBin.getAbsolutePath(),
                    "-m", modelFile.getAbsolutePath(),
                    "--host", "127.0.0.1",
                    "--port", String.valueOf(StudioAiConfig.LLAMA_SERVER_PORT),
                    "-c", String.valueOf(ctx),
                    "-t", String.valueOf(threads)
                ));
                if (gpuLayers > 0) {
                    cmd.add("-ngl");
                    cmd.add(String.valueOf(gpuLayers));
                }
                ProcessBuilder pb = buildTermuxProcess(context, cmd);
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                mLlamaProcess = proc;
                mLoadedModelPath = ggufPath;

                // Drain stdout/stderr and retain the last few lines for diagnostics if startup fails
                final java.util.ArrayDeque<String> recentLogs = new java.util.ArrayDeque<>(12);
                mExecutor.execute(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            String trimmed = line.trim();
                            if (!trimmed.isEmpty()) {
                                synchronized (recentLogs) {
                                    if (recentLogs.size() >= 10) recentLogs.removeFirst();
                                    recentLogs.addLast(trimmed);
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                });

                long deadline = System.currentTimeMillis() + 90_000L;
                boolean notified503 = false;
                while (System.currentTimeMillis() < deadline) {
                    int health = probeLocalServerStatus();
                    if (health == 200) {
                        StudioAiConfig.setActiveGgufPath(context, ggufPath);
                        StudioAiConfig.setBackendMode(context, StudioAiConfig.BACKEND_LOCAL_LLAMA);
                        postMain(() -> cb.onFinished(true, "Loaded " + modelFile.getName() + " on LLama"));
                        return;
                    } else if (health == 503 && !notified503) {
                        notified503 = true;
                        postMain(() -> cb.onProgress("Warming weights for " + modelFile.getName() + "…", 65));
                    }
                    try {
                        int exitCode = proc.exitValue();
                        String lastErr = "";
                        synchronized (recentLogs) {
                            if (!recentLogs.isEmpty()) lastErr = recentLogs.peekLast();
                        }
                        String msg = "LLama server exited (" + exitCode + ")"
                            + (lastErr.isEmpty() ? "" : ": " + trimEllipsis(lastErr, 140));
                        mLoadedModelPath = null;
                        postMain(() -> cb.onFinished(false, msg));
                        return;
                    } catch (IllegalThreadStateException stillRunning) {
                        Thread.sleep(350);
                    }
                }
                postMain(() -> cb.onFinished(false, "Timed out waiting for LLama server to finish loading GGUF"));
            } catch (Throwable t) {
                mLoadedModelPath = null;
                postMain(() -> cb.onFinished(false, "Failed starting LLama: " + t.getMessage()));
            }
        });
    }

    /* ------------------------------------------------------------------------------------ */
    /* Unified Streaming Chat Completions (Local LLama + Cloud AI Modules)                  */
    /* ------------------------------------------------------------------------------------ */

    public void sendChatStreaming(@NonNull Context context,
                                  @NonNull List<ChatMessage> history,
                                  @NonNull String userPrompt,
                                  @NonNull StreamCallback cb) {
        sendChatStreaming(context, history, userPrompt, null, cb);
    }

    public void sendChatStreaming(@NonNull Context context,
                                  @NonNull List<ChatMessage> history,
                                  @NonNull String userPrompt,
                                  @Nullable String extraSystemContext,
                                  @NonNull StreamCallback cb) {
        final long reqSeq = allocateRequestSeq();
        mChatInFlight.set(true);
        mExecutor.execute(() -> {
            mActiveChatThread = Thread.currentThread();
            try {
                if (isRequestCancelled(reqSeq)) return;
                String backend = StudioAiConfig.getBackendMode(context);
                if (StudioAiConfig.BACKEND_LOCAL_LLAMA.equals(backend)) {
                    ensureLocalServerAndStream(context, reqSeq, history, userPrompt, extraSystemContext, cb);
                } else if (StudioAiConfig.BACKEND_LOCAL_SERVER.equals(backend)) {
                    String localUrl = StudioAiConfig.getLocalServerUrl(context);
                    streamOpenAiCompatible(
                        context,
                        reqSeq,
                        localUrl,
                        StudioAiConfig.getLocalServerModel(context),
                        StudioAiConfig.getLocalServerApiKey(context),
                        true,
                        history,
                        userPrompt,
                        extraSystemContext,
                        cb
                    );
                } else {
                    StudioAiConfig.EffectiveCloudConfig cloud = StudioAiConfig.resolveEffectiveCloudConfig(context);
                    streamOpenAiCompatible(
                        context,
                        reqSeq,
                        cloud.baseUrl,
                        cloud.model,
                        cloud.apiKey,
                        false,
                        history,
                        userPrompt,
                        extraSystemContext,
                        cb
                    );
                }
            } finally {
                if (mActiveChatThread == Thread.currentThread()) mActiveChatThread = null;
                if (mActiveRequestSeq.get() == reqSeq) mChatInFlight.set(false);
            }
        });
    }

    /**
     * Fast, lightweight non-streaming completion for AI Copilot (error diagnosis, contextual tips,
     * and smart suggestions). Supports Cloud AI (with automatic API key auto-fetch), Local AI
     * Servers (Ollama, LM Studio, external llama-server, KoboldCpp, vLLM), and warm local
     * {@code llama-server} (never cold-starts a heavy GGUF in the background; if local LLama is
     * cold and auto-fetch Cloud API key is available, seamlessly uses Cloud for Copilot).
     */
    public void sendQuickCompletion(@NonNull Context context,
                                    @NonNull String systemPrompt,
                                    @NonNull String userPrompt,
                                    int maxTokens,
                                    @NonNull QuickCallback cb) {
        mExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                String mode = StudioAiConfig.getBackendMode(context);
                boolean bypassProxy;
                String baseUrl;
                String model;
                String apiKey;

                if (StudioAiConfig.BACKEND_LOCAL_SERVER.equals(mode)) {
                    baseUrl = StudioAiConfig.getLocalServerUrl(context);
                    model = StudioAiConfig.getLocalServerModel(context);
                    apiKey = StudioAiConfig.getLocalServerApiKey(context);
                    bypassProxy = StudioAiConfig.isPrivateOrLocalUrl(baseUrl);
                } else if (StudioAiConfig.BACKEND_LOCAL_LLAMA.equals(mode)) {
                    if (isLocalServerHealthy()) {
                        syncRunningServerIfNeeded(context);
                        baseUrl = StudioAiConfig.LLAMA_LOCAL_BASE_URL + "/v1";
                        String p = mLoadedModelPath != null ? mLoadedModelPath : StudioAiConfig.getActiveGgufPath(context);
                        model = p.isEmpty() ? "local-model" : new File(p).getName();
                        apiKey = "";
                        bypassProxy = true;
                    } else if (StudioAiConfig.isAutoFetchCloudKeyEnabled(context)) {
                        // Seamless Cloud fallback for Copilot when local LLama isn't warm
                        StudioAiConfig.EffectiveCloudConfig cloud = StudioAiConfig.resolveEffectiveCloudConfig(context);
                        if (cloud.apiKey.isEmpty()) {
                            postMain(() -> cb.onResult(null, "Local LLama server not running"));
                            return;
                        }
                        baseUrl = cloud.baseUrl;
                        model = cloud.model;
                        apiKey = cloud.apiKey;
                        bypassProxy = StudioAiConfig.isPrivateOrLocalUrl(baseUrl);
                    } else {
                        postMain(() -> cb.onResult(null, "Local LLama server not running"));
                        return;
                    }
                } else {
                    StudioAiConfig.EffectiveCloudConfig cloud = StudioAiConfig.resolveEffectiveCloudConfig(context);
                    if (cloud.apiKey.isEmpty()) {
                        postMain(() -> cb.onResult(null, "Cloud API key not set"));
                        return;
                    }
                    baseUrl = cloud.baseUrl;
                    model = cloud.model;
                    apiKey = cloud.apiKey;
                    bypassProxy = StudioAiConfig.isPrivateOrLocalUrl(baseUrl);
                }

                String endpoint = baseUrl.endsWith("/") ? baseUrl + "chat/completions" : baseUrl + "/chat/completions";
                JSONObject body = new JSONObject();
                body.put("model", model);
                body.put("stream", false);
                body.put("temperature", 0.25);
                body.put("max_tokens", Math.max(48, Math.min(640, maxTokens)));

                JSONArray msgs = new JSONArray();
                JSONObject sys = new JSONObject();
                sys.put("role", "system");
                sys.put("content", systemPrompt);
                msgs.put(sys);
                JSONObject usr = new JSONObject();
                usr.put("role", "user");
                usr.put("content", userPrompt);
                msgs.put(usr);
                body.put("messages", msgs);

                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                int code = -1;
                String errBody = "";
                for (int attempt = 0; attempt < 2; attempt++) {
                    if (conn != null) conn.disconnect();
                    conn = bypassProxy
                        ? (HttpURLConnection) new URL(endpoint).openConnection(Proxy.NO_PROXY)
                        : openConnectionRespectingProxy(context, endpoint, 8_000, 22_000);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(8_000);
                    conn.setReadTimeout(22_000);
                    conn.setRequestProperty("Content-Type", "application/json");
                    if (!apiKey.isEmpty()) {
                        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                    }
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload);
                        os.flush();
                    }

                    code = conn.getResponseCode();
                    if (code >= 200 && code < 300) {
                        break;
                    }
                    errBody = readStreamAll(conn.getErrorStream());
                    if (attempt == 0 && isTransientHttpStatus(code)) {
                        try { Thread.sleep(1_200L); } catch (InterruptedException ignored) { break; }
                    } else {
                        break;
                    }
                }
                if (code < 200 || code >= 300) {
                    final String friendly = extractFriendlyApiError(code, errBody);
                    postMain(() -> cb.onResult(null, friendly));
                    return;
                }
                String raw = readStreamAllLarge(conn.getInputStream());
                JSONObject json = new JSONObject(raw);
                JSONArray choices = json.optJSONArray("choices");
                String content = "";
                if (choices != null && choices.length() > 0) {
                    JSONObject msgObj = choices.getJSONObject(0).optJSONObject("message");
                    if (msgObj != null && !msgObj.isNull("content")) {
                        content = stripReasoningTags(msgObj.optString("content", "")).trim();
                    }
                }
                final String finalContent = content;
                postMain(() -> cb.onResult(finalContent.isEmpty() ? null : finalContent,
                    finalContent.isEmpty() ? "Empty reply" : null));
            } catch (Throwable t) {
                postMain(() -> cb.onResult(null, t.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void ensureLocalServerAndStream(@NonNull Context context,
                                            long reqSeq,
                                            @NonNull List<ChatMessage> history,
                                            @NonNull String userPrompt,
                                            @Nullable String extraSystemContext,
                                            @NonNull StreamCallback cb) {
        if (isRequestCancelled(reqSeq)) return;
        if (!StudioAiConfig.isLlamaBinaryInstalled()) {
            postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError("LLama engine is not installed yet. Tap 'Config' → 'Engine' → 'Install LLama', or switch to Cloud."); });
            return;
        }
        String modelPath = StudioAiConfig.getActiveGgufPath(context);
        if (modelPath.isEmpty() || !new File(modelPath).isFile()) {
            List<File> avail = listAvailableGgufFiles();
            if (!avail.isEmpty()) {
                modelPath = avail.get(0).getAbsolutePath();
                StudioAiConfig.setActiveGgufPath(context, modelPath);
            } else {
                StudioAiConfig.setActiveGgufPath(context, "");
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError("No GGUF model loaded yet. Tap 'Config' → 'Models' to download or import any .gguf file."); });
                return;
            }
        }

        syncRunningServerIfNeeded(context);
        if (isRequestCancelled(reqSeq)) return;
        if (!isLocalServerHealthy() || !modelPath.equals(mLoadedModelPath)) {
            final Object latch = new Object();
            final boolean[] startedOk = {false};
            final String[] startErr = {""};
            startLocalServer(context, modelPath, new ProgressCallback() {
                @Override
                public void onProgress(@NonNull String statusText, int percent) {}

                @Override
                public void onFinished(boolean success, @NonNull String message) {
                    startedOk[0] = success;
                    startErr[0] = message;
                    synchronized (latch) { latch.notifyAll(); }
                }
            });
            synchronized (latch) {
                try { latch.wait(95_000L); } catch (InterruptedException ignored) {}
            }
            if (isRequestCancelled(reqSeq)) return;
            if (!startedOk[0]) {
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError(startErr[0]); });
                return;
            }
        }

        if (isRequestCancelled(reqSeq)) return;
        streamOpenAiCompatible(
            context,
            reqSeq,
            StudioAiConfig.LLAMA_LOCAL_BASE_URL + "/v1",
            new File(modelPath).getName(),
            "",
            true,
            history,
            userPrompt,
            extraSystemContext,
            cb
        );
    }

    private void streamOpenAiCompatible(@NonNull Context context,
                                        long reqSeq,
                                        @NonNull String baseUrl,
                                        @NonNull String model,
                                        @NonNull String apiKey,
                                        boolean isLocal,
                                        @NonNull List<ChatMessage> history,
                                        @NonNull String userPrompt,
                                        @Nullable String extraSystemContext,
                                        @NonNull StreamCallback cb) {
        HttpURLConnection conn = null;
        try {
            if (isRequestCancelled(reqSeq)) return;
            String endpoint = baseUrl.endsWith("/") ? baseUrl + "chat/completions" : baseUrl + "/chat/completions";
            if (!isLocal && apiKey.isEmpty()) {
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError("Cloud API key not configured. Tap 'Config' → 'Cloud' → 'Auto-Fetch Key' or enter your API key."); });
                return;
            }

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("stream", true);
            body.put("temperature", StudioAiConfig.getTemperature(context));
            body.put("max_tokens", 1024);

            JSONArray msgs = new JSONArray();
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            String sysPrompt = StudioAiConfig.getEffectiveSystemPrompt(context);
            if (extraSystemContext != null && !extraSystemContext.trim().isEmpty()) {
                sysPrompt = sysPrompt + "\n\nLive terminal & environment state:\n" + extraSystemContext.trim();
            }
            sys.put("content", sysPrompt);
            msgs.put(sys);

            int startIdx = Math.max(0, history.size() - 10);
            for (int i = startIdx; i < history.size(); i++) {
                ChatMessage cm = history.get(i);
                JSONObject m = new JSONObject();
                m.put("role", cm.role);
                m.put("content", cm.content);
                msgs.put(m);
            }
            JSONObject u = new JSONObject();
            u.put("role", "user");
            u.put("content", userPrompt);
            msgs.put(u);
            body.put("messages", msgs);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            boolean bypassProxy = isLocal || StudioAiConfig.isPrivateOrLocalUrl(endpoint);
            int code = -1;
            String errBody = "";
            for (int attempt = 0; attempt < 2; attempt++) {
                if (isRequestCancelled(reqSeq)) return;
                if (conn != null) conn.disconnect();
                conn = bypassProxy
                    ? (HttpURLConnection) new URL(endpoint).openConnection(Proxy.NO_PROXY)
                    : openConnectionRespectingProxy(context, endpoint, 15_000, 90_000);
                mActiveChatConn = conn;
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(90_000);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "text/event-stream");
                if (!apiKey.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                }

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload);
                    os.flush();
                }

                if (isRequestCancelled(reqSeq)) return;
                code = conn.getResponseCode();
                if (isRequestCancelled(reqSeq)) return;
                if (code >= 200 && code < 300) {
                    break;
                }
                errBody = readStreamAll(conn.getErrorStream());
                if (attempt == 0 && isTransientHttpStatus(code)) {
                    try { Thread.sleep(1_200L); } catch (InterruptedException ignored) { break; }
                } else {
                    break;
                }
            }
            if (code < 200 || code >= 300) {
                String msg = extractFriendlyApiError(code, errBody);
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError(msg); });
                return;
            }

            StringBuilder full = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (isRequestCancelled(reqSeq)) return;
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    if (trimmed.startsWith("data:")) {
                        String data = trimmed.substring(5).trim();
                        if ("[DONE]".equals(data)) break;
                        try {
                            JSONObject chunk = new JSONObject(data);
                            JSONArray choices = chunk.optJSONArray("choices");
                            if (choices != null && choices.length() > 0) {
                                JSONObject c0 = choices.optJSONObject(0);
                                if (c0 != null) {
                                    JSONObject delta = c0.optJSONObject("delta");
                                    String piece = (delta != null && !delta.isNull("content"))
                                        ? delta.optString("content", "") : "";
                                    if (piece.isEmpty()) {
                                        JSONObject msgObj = c0.optJSONObject("message");
                                        if (msgObj != null && !msgObj.isNull("content")) {
                                            piece = msgObj.optString("content", "");
                                        }
                                    }
                                    if (!piece.isEmpty()) {
                                        full.append(piece);
                                        final String d = piece;
                                        final String snap = full.toString();
                                        postMain(() -> {
                                            if (!isRequestCancelled(reqSeq)) cb.onToken(d, snap);
                                        });
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    } else if (trimmed.startsWith("{")) {
                        // Non-streaming JSON fallback
                        try {
                            JSONObject json = new JSONObject(trimmed);
                            JSONArray choices = json.optJSONArray("choices");
                            if (choices != null && choices.length() > 0) {
                                JSONObject msgObj = choices.getJSONObject(0).optJSONObject("message");
                                if (msgObj != null && !msgObj.isNull("content")) {
                                    String content = msgObj.optString("content", "");
                                    if (!content.isEmpty()) {
                                        full.append(content);
                                        final String snap = full.toString();
                                        postMain(() -> {
                                            if (!isRequestCancelled(reqSeq)) cb.onToken(content, snap);
                                        });
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }

            if (isRequestCancelled(reqSeq)) return;
            final String result = full.toString().trim();
            if (result.isEmpty()) {
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError("AI returned an empty response."); });
            } else {
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onComplete(result); });
            }
        } catch (Throwable t) {
            if (!isRequestCancelled(reqSeq)) {
                postMain(() -> { if (!isRequestCancelled(reqSeq)) cb.onError("AI request failed: " + t.getMessage()); });
            }
        } finally {
            if (mActiveChatConn == conn) mActiveChatConn = null;
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Strips reasoning-model chain-of-thought tags ({@code <think>...</think>}) emitted by
     * DeepSeek-R1, Qwen 3, Ollama thinking models, etc. so structured parsers read only the final reply.
     */
    @NonNull
    public static String stripReasoningTags(@Nullable String text) {
        if (text == null || text.isEmpty()) return "";
        String cleaned = text.replaceAll("(?is)<think>.*?</think>", "").trim();
        // Handle truncated unclosed <think> block if max_tokens ran out mid-thought
        int openIdx = cleaned.toLowerCase(Locale.ROOT).indexOf("<think>");
        if (openIdx >= 0) {
            cleaned = cleaned.substring(0, openIdx).trim();
        }
        return cleaned;
    }

    private static boolean isTransientHttpStatus(int code) {
        return code == 429 || code == 502 || code == 503 || code == 504;
    }

    /** Extracts a human-readable error message from OpenAI / Gemini / Groq / Ollama JSON error payloads. */
    @NonNull
    public static String extractFriendlyApiError(int code, @Nullable String rawBody) {
        String extracted = "";
        if (rawBody != null && !rawBody.trim().isEmpty()) {
            try {
                JSONObject obj = new JSONObject(rawBody.trim());
                JSONObject errObj = obj.optJSONObject("error");
                if (errObj != null) {
                    extracted = errObj.optString("message", "").trim();
                } else {
                    extracted = obj.optString("message", obj.optString("error", "")).trim();
                }
            } catch (Throwable ignored) {
                extracted = rawBody.trim();
            }
        }
        String hint;
        if (code == 401 || code == 403) hint = "Invalid or expired API key";
        else if (code == 429) hint = "Rate limit or quota reached";
        else if (code == 404) hint = "Model or endpoint not found";
        else if (code >= 500) hint = "AI server temporarily unavailable";
        else hint = "AI backend HTTP " + code;

        if (!extracted.isEmpty()) {
            return hint + " (HTTP " + code + "): " + trimEllipsis(extracted, 180);
        }
        return hint + " (HTTP " + code + ")";
    }

    /**
     * Extracts the first shell command inside a fenced code block, preferring explicit shell
     * blocks ({@code ```sh}, {@code ```bash}, {@code ```zsh}, {@code ```shell}) over non-shell
     * blocks ({@code ```json}, {@code ```python}, etc.) and stripping leading {@code $ } prompts.
     */
    @Nullable
    public static String extractFirstShellCommand(@NonNull String text) {
        String cleaned = stripReasoningTags(text);
        if (cleaned.isEmpty()) return null;
        String fallbackUnlabeled = null;
        int pos = 0;
        while (pos < cleaned.length()) {
            int start = cleaned.indexOf("```", pos);
            if (start < 0) break;
            int lineEnd = cleaned.indexOf('\n', start + 3);
            if (lineEnd < 0) break;
            int end = cleaned.indexOf("```", lineEnd + 1);
            if (end < 0) break;

            String lang = cleaned.substring(start + 3, lineEnd).trim().toLowerCase(Locale.ROOT);
            String code = normalizeExtractedShellBlock(cleaned.substring(lineEnd + 1, end));
            if (code != null) {
                if ("sh".equals(lang) || "bash".equals(lang) || "zsh".equals(lang)
                    || "shell".equals(lang) || "console".equals(lang) || "termux".equals(lang)) {
                    return code;
                }
                if (lang.isEmpty() && fallbackUnlabeled == null) {
                    fallbackUnlabeled = code;
                }
            }
            pos = end + 3;
        }
        return fallbackUnlabeled;
    }

    @Nullable
    private static String normalizeExtractedShellBlock(@NonNull String rawCode) {
        StringBuilder out = new StringBuilder();
        for (String line : rawCode.replace("\r\n", "\n").split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("$ ")) t = t.substring(2).trim();
            if (t.isEmpty()) continue;
            if (out.length() > 0) out.append(" && ");
            out.append(t);
        }
        String res = out.toString().trim();
        return res.isEmpty() ? null : res;
    }

    @NonNull
    private static ProcessBuilder buildTermuxProcess(@NonNull Context context, @NonNull List<String> cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
        String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
        pb.directory(new File(home));
        pb.environment().put("PREFIX", prefix);
        pb.environment().put("HOME", home);
        pb.environment().put("TMPDIR", prefix + "/tmp");
        pb.environment().put("PATH", prefix + "/bin:" + pb.environment().get("PATH"));
        pb.environment().put("LD_LIBRARY_PATH", prefix + "/lib");
        if (StudioPrefsManager.isProxyTunnelEnabled(context)) {
            StudioProtectiveProxyServer proxy = StudioProtectiveProxyServer.getInstance(context);
            if (proxy.isRunning()) {
                String ep = proxy.getLocalEndpoint();
                pb.environment().put("HTTP_PROXY", ep);
                pb.environment().put("HTTPS_PROXY", ep);
                pb.environment().put("NO_PROXY", StudioSessionEnvironment.NO_PROXY_VALUE);
            }
        }
        return pb;
    }

    @NonNull
    private static HttpURLConnection openConnectionRespectingProxy(@NonNull Context context, @NonNull String urlStr,
                                                                   int connectMs, int readMs) throws Exception {
        HttpURLConnection conn;
        StudioProtectiveProxyServer proxy = StudioProtectiveProxyServer.getInstance(context);
        if (StudioPrefsManager.isProxyTunnelEnabled(context) && proxy.isRunning() && proxy.getBoundPort() > 0) {
            Proxy p = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxy.getBoundPort()));
            conn = (HttpURLConnection) new URL(urlStr).openConnection(p);
        } else {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
        }
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        return conn;
    }

    @NonNull
    private static String readStreamAll(@Nullable InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 1024) sb.append(line).append(' ');
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    private static String readStreamAllLarge(@Nullable InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 65_536) sb.append(line).append('\n');
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    private static String trimEllipsis(@NonNull String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
