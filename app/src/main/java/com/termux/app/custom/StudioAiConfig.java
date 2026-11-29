package com.termux.app.custom;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Configuration &amp; model catalog for the **Termux Studio `llama.cpp` AI Suite Plugin**.
 * Stores AI name, custom wake word, mic wake toggle, active local GGUF model, and Cloud AI module
 * settings (with cloud API keys encrypted via {@link NativeSecretSafeStore}).
 */
public final class StudioAiConfig {

    public static final String BACKEND_LOCAL_LLAMA = "local_llama";
    public static final String BACKEND_CLOUD = "cloud_api";

    public static final int LLAMA_SERVER_PORT = 11434;
    public static final String LLAMA_LOCAL_BASE_URL = "http://127.0.0.1:" + LLAMA_SERVER_PORT;

    private static final String PREF_PLUGIN_INSTALLED = "studio_ai_module_activated";
    private static final String PREF_AI_NAME = "studio_ai_name";
    private static final String PREF_WAKE_WORD = "studio_ai_wake_word";
    private static final String PREF_MIC_WAKE_ENABLED = "studio_ai_mic_wake_enabled";
    private static final String PREF_BACKEND_MODE = "studio_ai_backend_mode";
    private static final String PREF_ACTIVE_GGUF_PATH = "studio_ai_active_gguf_path";
    private static final String PREF_LLAMA_CTX_SIZE = "studio_ai_llama_ctx";
    private static final String PREF_LLAMA_THREADS = "studio_ai_llama_threads";
    private static final String PREF_CLOUD_PROVIDER = "studio_ai_cloud_provider";
    private static final String PREF_CLOUD_BASE_URL = "studio_ai_cloud_base_url";
    private static final String PREF_CLOUD_MODEL = "studio_ai_cloud_model";
    private static final String PREF_SYSTEM_PROMPT = "studio_ai_system_prompt";
    private static final String PREF_HIDDEN_CATALOG_MODELS = "studio_ai_hidden_catalog_models";
    private static final String PREF_AI_COPILOT_ENABLED = "studio_ai_copilot_enabled";
    public static final String PREF_AI_FEATURES_ENABLED = "studio_ai_features_enabled";
    private static final String SAFE_CLOUD_API_KEY_CTX = "ai_suite:cloud_api_key";

    public static final class CatalogModel {
        @NonNull public final String displayName;
        @NonNull public final String fileName;
        @NonNull public final String sizeLabel;
        @NonNull public final String downloadUrl;
        @NonNull public final String description;

        public CatalogModel(@NonNull String displayName, @NonNull String fileName,
                            @NonNull String sizeLabel, @NonNull String downloadUrl,
                            @NonNull String description) {
            this.displayName = displayName;
            this.fileName = fileName;
            this.sizeLabel = sizeLabel;
            this.downloadUrl = downloadUrl;
            this.description = description;
        }
    }

    public static final class CloudPreset {
        @NonNull public final String id;
        @NonNull public final String label;
        @NonNull public final String baseUrl;
        @NonNull public final String defaultModel;

        public CloudPreset(@NonNull String id, @NonNull String label,
                           @NonNull String baseUrl, @NonNull String defaultModel) {
            this.id = id;
            this.label = label;
            this.baseUrl = baseUrl;
            this.defaultModel = defaultModel;
        }
    }

    /** Verified direct coding-focused GGUF model catalog downloadable straight into ~/models/. */
    public static final List<CatalogModel> MODEL_CATALOG = Collections.unmodifiableList(Arrays.asList(
        new CatalogModel(
            "Qwen2.5-Coder 1.5B Instruct (Q4_K_M · Fast Default)",
            "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            "~1.1 GB",
            "https://huggingface.co/Qwen/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            "Fast, accurate Bash, Linux, Python, C/C++ & Android coding assistant"
        ),
        new CatalogModel(
            "Qwen2.5-Coder 3B Instruct (Q4_K_M · Recommended)",
            "qwen2.5-coder-3b-instruct-q4_k_m.gguf",
            "~2.0 GB",
            "https://huggingface.co/Qwen/Qwen2.5-Coder-3B-Instruct-GGUF/resolve/main/qwen2.5-coder-3b-instruct-q4_k_m.gguf",
            "Sweet-spot on-device coding, debugging & shell scripting specialist"
        ),
        new CatalogModel(
            "Qwen2.5-Coder 7B Instruct (Q4_K_M · Flagship)",
            "qwen2.5-coder-7b-instruct-q4_k_m.gguf",
            "~4.7 GB",
            "https://huggingface.co/Qwen/Qwen2.5-Coder-7B-Instruct-GGUF/resolve/main/qwen2.5-coder-7b-instruct-q4_k_m.gguf",
            "Full-stack coding & architecture powerhouse for high-RAM Snapdragon devices"
        ),
        new CatalogModel(
            "Qwen3 4B (Q4_K_M · Coding + Reasoning)",
            "Qwen3-4B-Q4_K_M.gguf",
            "~2.5 GB",
            "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            "Next-gen Qwen3 reasoning & coding model with crisp instruction following"
        ),
        new CatalogModel(
            "DeepSeek-R1 Distill Qwen 1.5B (Q4_K_M)",
            "DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            "~1.1 GB",
            "https://huggingface.co/bartowski/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            "Compact step-by-step reasoning & debugging model"
        ),
        new CatalogModel(
            "Qwen2.5-Coder 0.5B Instruct (Q4_K_M · Ultra-Light)",
            "qwen2.5-coder-0.5b-instruct-q4_k_m.gguf",
            "~400 MB",
            "https://huggingface.co/Qwen/Qwen2.5-Coder-0.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-0.5b-instruct-q4_k_m.gguf",
            "Instant download, ultra-low RAM shell & quick code helper"
        )
    ));

    /** OpenAI-compatible Cloud AI coding presets. */
    public static final List<CloudPreset> CLOUD_PRESETS = Collections.unmodifiableList(Arrays.asList(
        new CloudPreset("openai", "OpenAI (Coding)", "https://api.openai.com/v1", "gpt-4.1"),
        new CloudPreset("openrouter_claude", "OpenRouter · Claude Sonnet 4", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4"),
        new CloudPreset("openrouter_qwen_coder", "OpenRouter · Qwen2.5 Coder 32B", "https://openrouter.ai/api/v1", "qwen/qwen-2.5-coder-32b-instruct"),
        new CloudPreset("deepseek", "DeepSeek Chat (Coding)", "https://api.deepseek.com/v1", "deepseek-chat"),
        new CloudPreset("deepseek_r1", "DeepSeek Reasoner (R1)", "https://api.deepseek.com/v1", "deepseek-reasoner"),
        new CloudPreset("gemini", "Google Gemini 2.5 Pro", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-pro"),
        new CloudPreset("groq", "Groq Cloud (Fast)", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
        new CloudPreset("custom", "Custom OpenAI-Compatible Endpoint", "https://api.openai.com/v1", "gpt-4.1")
    ));

    private StudioAiConfig() {}

    @NonNull
    public static File getModelsDir() {
        File dir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "models");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        return dir;
    }

    public static boolean isLlamaBinaryInstalled() {
        File server = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/llama-server");
        File cli = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/llama-cli");
        return (server.isFile() && server.canExecute()) || (cli.isFile() && cli.canExecute());
    }

    public static boolean isModuleActivated(@NonNull Context context) {
        return StudioPrefsManager.safeGetBoolean(
            StudioPrefsManager.getSharedPreferences(context), PREF_PLUGIN_INSTALLED, false);
    }

    public static void setModuleActivated(@NonNull Context context, boolean activated) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_PLUGIN_INSTALLED, activated)
            .apply();
    }

    public static boolean isPluginInstalled(@NonNull Context context) {
        return isModuleActivated(context);
    }

    public static void setPluginInstalled(@NonNull Context context, boolean installed) {
        setModuleActivated(context, installed);
    }

    @NonNull
    public static String getAiName(@NonNull Context context) {
        String name = StudioPrefsManager.getSharedPreferences(context).getString(PREF_AI_NAME, "Atlas");
        return (name == null || name.trim().isEmpty()) ? "Atlas" : name.trim();
    }

    public static void setAiName(@NonNull Context context, @NonNull String name) {
        String clean = name.trim();
        if (clean.isEmpty()) clean = "Atlas";
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_AI_NAME, clean)
            .apply();
    }

    @NonNull
    public static String getWakeWord(@NonNull Context context) {
        String def = "hey " + getAiName(context).toLowerCase(Locale.ROOT);
        String w = StudioPrefsManager.getSharedPreferences(context).getString(PREF_WAKE_WORD, def);
        return (w == null || w.trim().isEmpty()) ? def : w.trim();
    }

    public static void setWakeWord(@NonNull Context context, @NonNull String wakeWord) {
        String clean = wakeWord.trim();
        if (clean.isEmpty()) clean = "hey " + getAiName(context).toLowerCase(Locale.ROOT);
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_WAKE_WORD, clean)
            .apply();
    }

    public static boolean isMicWakeEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_MIC_WAKE_ENABLED, false);
    }

    public static void setMicWakeEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_MIC_WAKE_ENABLED, enabled)
            .apply();
    }

    @NonNull
    public static String getBackendMode(@NonNull Context context) {
        String mode = StudioPrefsManager.getSharedPreferences(context).getString(PREF_BACKEND_MODE, BACKEND_LOCAL_LLAMA);
        return BACKEND_CLOUD.equals(mode) ? BACKEND_CLOUD : BACKEND_LOCAL_LLAMA;
    }

    public static void setBackendMode(@NonNull Context context, @NonNull String mode) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_BACKEND_MODE, BACKEND_CLOUD.equals(mode) ? BACKEND_CLOUD : BACKEND_LOCAL_LLAMA)
            .apply();
    }

    @NonNull
    public static String getActiveGgufPath(@NonNull Context context) {
        String p = StudioPrefsManager.getSharedPreferences(context).getString(PREF_ACTIVE_GGUF_PATH, "");
        return p != null ? p.trim() : "";
    }

    public static void setActiveGgufPath(@NonNull Context context, @NonNull String path) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_ACTIVE_GGUF_PATH, path.trim())
            .apply();
    }

    public static int getLlamaContextSize(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getInt(PREF_LLAMA_CTX_SIZE, 4096);
    }

    public static void setLlamaContextSize(@NonNull Context context, int ctxSize) {
        int clamped = Math.max(1024, Math.min(16384, ctxSize));
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putInt(PREF_LLAMA_CTX_SIZE, clamped)
            .apply();
    }

    public static int getLlamaThreads(@NonNull Context context) {
        int cpus = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
        return StudioPrefsManager.getSharedPreferences(context).getInt(PREF_LLAMA_THREADS, cpus);
    }

    /**
     * Master privacy / convenience switch for live AI assistant features (AI predictions,
     * autocorrect, Copilot monitoring, command learning &amp; proactive notification dot).
     * Turning this off keeps the AI chat interfaces and HUD icon available. Default true.
     */
    public static boolean isAiFeaturesEnabled(@NonNull Context context) {
        return StudioPrefsManager.safeGetBoolean(
            StudioPrefsManager.getSharedPreferences(context), PREF_AI_FEATURES_ENABLED, true);
    }

    public static void setAiFeaturesEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_AI_FEATURES_ENABLED, enabled)
            .apply();
    }

    /** True when the AI chat interfaces (sidebar, HUD drop-down) and HUD icon should be available. */
    public static boolean isAiUiAvailable(@NonNull Context context) {
        return isModuleActivated(context);
    }

    public static boolean isAiCopilotEnabled(@NonNull Context context) {
        return isAiFeaturesEnabled(context) && StudioPrefsManager.safeGetBoolean(
            StudioPrefsManager.getSharedPreferences(context), PREF_AI_COPILOT_ENABLED, true);
    }

    public static void setAiCopilotEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_AI_COPILOT_ENABLED, enabled)
            .apply();
    }

    /**
     * Returns true when the AI module is activated AND a usable AI backend is configured/loaded
     * (either Cloud API key set, or a valid local GGUF model).
     */
    public static boolean isAiLoadedAndReady(@NonNull Context context) {
        if (!isModuleActivated(context)) return false;
        if (BACKEND_CLOUD.equals(getBackendMode(context))) {
            return !getCloudApiKey(context).trim().isEmpty();
        }
        String loaded = StudioLlamaBackend.getInstance().getLoadedModelPath();
        if (loaded != null && new File(loaded).isFile()) return true;
        String active = getActiveGgufPath(context);
        return !active.isEmpty() && new File(active).isFile();
    }

    @NonNull
    public static java.util.Set<String> getHiddenCatalogFiles(@NonNull Context context) {
        java.util.Set<String> raw = StudioPrefsManager.getSharedPreferences(context)
            .getStringSet(PREF_HIDDEN_CATALOG_MODELS, null);
        return raw != null ? new java.util.HashSet<>(raw) : new java.util.HashSet<>();
    }

    public static void hideCatalogModel(@NonNull Context context, @NonNull String fileName) {
        java.util.Set<String> hidden = getHiddenCatalogFiles(context);
        hidden.add(fileName);
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putStringSet(PREF_HIDDEN_CATALOG_MODELS, hidden)
            .apply();
    }

    public static void restoreHiddenCatalogModels(@NonNull Context context) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .remove(PREF_HIDDEN_CATALOG_MODELS)
            .apply();
    }

    @NonNull
    public static List<CatalogModel> getVisibleCatalogModels(@NonNull Context context) {
        java.util.Set<String> hidden = getHiddenCatalogFiles(context);
        List<CatalogModel> visible = new java.util.ArrayList<>();
        for (CatalogModel m : MODEL_CATALOG) {
            if (!hidden.contains(m.fileName)) {
                visible.add(m);
            }
        }
        return visible;
    }

    @NonNull
    public static String getCloudProviderId(@NonNull Context context) {
        String id = StudioPrefsManager.getSharedPreferences(context).getString(PREF_CLOUD_PROVIDER, "openai");
        return (id == null || id.trim().isEmpty()) ? "openai" : id.trim();
    }

    @NonNull
    public static String getCloudBaseUrl(@NonNull Context context) {
        String url = StudioPrefsManager.getSharedPreferences(context).getString(PREF_CLOUD_BASE_URL, "https://api.openai.com/v1");
        return (url == null || url.trim().isEmpty()) ? "https://api.openai.com/v1" : url.trim();
    }

    @NonNull
    public static String getCloudModel(@NonNull Context context) {
        String m = StudioPrefsManager.getSharedPreferences(context).getString(PREF_CLOUD_MODEL, "gpt-4.1");
        return (m == null || m.trim().isEmpty()) ? "gpt-4.1" : m.trim();
    }

    public static void saveCloudConfig(@NonNull Context context, @NonNull String providerId,
                                       @NonNull String baseUrl, @NonNull String model,
                                       @Nullable String apiKey) {
        SharedPreferences.Editor ed = StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_CLOUD_PROVIDER, providerId)
            .putString(PREF_CLOUD_BASE_URL, baseUrl.trim())
            .putString(PREF_CLOUD_MODEL, model.trim());
        ed.apply();

        if (apiKey != null && !apiKey.trim().isEmpty()) {
            String key = apiKey.trim();
            NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                UUID.randomUUID().toString(),
                NativeSecretSafeStore.EntryType.KEY,
                "AI Cloud API Key (" + providerId + ")",
                key,
                SAFE_CLOUD_API_KEY_CTX,
                NativeSecretSafeStore.sha256Short(key),
                System.currentTimeMillis()
            );
            NativeSecretSafeStore.upsertEntry(context, entry);
        }
    }

    @NonNull
    public static String getCloudApiKey(@NonNull Context context) {
        NativeSecretSafeStore.SafeEntry entry = NativeSecretSafeStore.findByContext(
            context, NativeSecretSafeStore.EntryType.KEY, SAFE_CLOUD_API_KEY_CTX);
        return entry != null ? entry.secretValue : "";
    }

    @NonNull
    public static String getDefaultSystemPrompt(@NonNull Context context) {
        return "You are " + getAiName(context) + ", an expert coding, Linux, remote server (SSH/SFTP), and Android Termux Studio terminal AI assistant. "
            + "You receive live visibility into the user's active terminal screen, active environment (Termux Native, PRoot Linux distro, or remote SSH server), "
            + "actually installed commands/packages, and built-in Termux Studio CLI tools (such as `nfc-bridge`/`studio-nfc` for the NFC & HCE emulator, "
            + "`usb-bridge`, `bytemixer`, `vault`, `open`, `preview`). "
            + "Always tailor your answers and ```bash commands to the exact active environment, OS, package manager, and available tools shown in the live context. "
            + "Never suggest `sudo` in Termux Native, and never pretend a missing tool is installed without offering the right install command first. "
            + "Be concise, accurate, and directly actionable.";
    }

    @NonNull
    public static String getCustomSystemPrompt(@NonNull Context context) {
        String custom = StudioPrefsManager.getSharedPreferences(context).getString(PREF_SYSTEM_PROMPT, "");
        return custom != null ? custom.trim() : "";
    }

    public static void setCustomSystemPrompt(@NonNull Context context, @Nullable String prompt) {
        String clean = prompt != null ? prompt.trim() : "";
        SharedPreferences.Editor ed = StudioPrefsManager.getSharedPreferences(context).edit();
        if (clean.isEmpty()) {
            ed.remove(PREF_SYSTEM_PROMPT);
        } else {
            ed.putString(PREF_SYSTEM_PROMPT, clean);
        }
        ed.apply();
    }

    public static void resetCustomSystemPrompt(@NonNull Context context) {
        StudioPrefsManager.getSharedPreferences(context).edit().remove(PREF_SYSTEM_PROMPT).apply();
    }

    @NonNull
    public static String getEffectiveSystemPrompt(@NonNull Context context) {
        String custom = getCustomSystemPrompt(context);
        return !custom.isEmpty() ? custom : getDefaultSystemPrompt(context);
    }

    @NonNull
    public static String getActiveModelDisplayLabel(@NonNull Context context) {
        if (BACKEND_CLOUD.equals(getBackendMode(context))) {
            return "Cloud · " + getCloudModel(context);
        }
        String path = getActiveGgufPath(context);
        if (path.isEmpty() || !new File(path).isFile()) return "LLama · No GGUF loaded";
        return "LLama · " + new File(path).getName();
    }
}
