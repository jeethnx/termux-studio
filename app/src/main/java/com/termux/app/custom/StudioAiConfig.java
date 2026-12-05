package com.termux.app.custom;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Configuration, model catalog, local AI server presets, and Cloud API key auto-fetch engine
 * for the **Termux Studio AI Suite &amp; Copilot**.
 *
 * <p>Supports three backends:</p>
 * <ul>
 *   <li>{@link #BACKEND_LOCAL_LLAMA}: Built-in Termux {@code llama.cpp} ({@code llama-server}) with GGUF models.</li>
 *   <li>{@link #BACKEND_LOCAL_SERVER}: External / LAN / on-device OpenAI-compatible or Ollama servers
 *       (Ollama, LM Studio, external {@code llama-server}, KoboldCpp, vLLM/LocalAI, Jan, custom LAN).</li>
 *   <li>{@link #BACKEND_CLOUD}: OpenAI-compatible Cloud AI providers with automatic API key discovery
 *       from the encrypted Secret Safe Vault, environment variables, and Termux shell dotfiles.</li>
 * </ul>
 */
public final class StudioAiConfig {

    public static final String BACKEND_LOCAL_LLAMA = "local_llama";
    public static final String BACKEND_LOCAL_SERVER = "local_server";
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
    private static final String PREF_LLAMA_GPU_LAYERS = "studio_ai_llama_gpu_layers";
    private static final String PREF_TEMPERATURE = "studio_ai_temperature";

    private static final String PREF_LOCAL_SERVER_PRESET = "studio_ai_local_server_preset";
    private static final String PREF_LOCAL_SERVER_URL = "studio_ai_local_server_url";
    private static final String PREF_LOCAL_SERVER_MODEL = "studio_ai_local_server_model";

    private static final String PREF_CLOUD_PROVIDER = "studio_ai_cloud_provider";
    private static final String PREF_CLOUD_BASE_URL = "studio_ai_cloud_base_url";
    private static final String PREF_CLOUD_MODEL = "studio_ai_cloud_model";
    private static final String PREF_AUTO_FETCH_CLOUD_KEY = "studio_ai_auto_fetch_cloud_key";
    private static final String PREF_CLOUD_KEY_SOURCE = "studio_ai_cloud_key_source";

    private static final String PREF_SYSTEM_PROMPT = "studio_ai_system_prompt";
    private static final String PREF_HIDDEN_CATALOG_MODELS = "studio_ai_hidden_catalog_models";
    private static final String PREF_AI_COPILOT_ENABLED = "studio_ai_copilot_enabled";
    public static final String PREF_AI_FEATURES_ENABLED = "studio_ai_features_enabled";

    private static final String SAFE_CLOUD_API_KEY_CTX = "ai_suite:cloud_api_key";
    private static final String SAFE_CLOUD_API_KEY_PREFIX = "ai_suite:cloud_api_key:";
    private static final String SAFE_LOCAL_SERVER_KEY_CTX = "ai_suite:local_server_api_key";

    private static volatile long sLastAutoFetchScanMs = 0L;
    @Nullable private static volatile AutoFetchResult sCachedAutoFetchResult = null;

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

    public static final class LocalServerPreset {
        @NonNull public final String id;
        @NonNull public final String label;
        @NonNull public final String baseUrl;
        @NonNull public final String defaultModel;
        public final int defaultPort;
        @NonNull public final String probePath;

        public LocalServerPreset(@NonNull String id, @NonNull String label,
                                 @NonNull String baseUrl, @NonNull String defaultModel,
                                 int defaultPort, @NonNull String probePath) {
            this.id = id;
            this.label = label;
            this.baseUrl = baseUrl;
            this.defaultModel = defaultModel;
            this.defaultPort = defaultPort;
            this.probePath = probePath;
        }
    }

    public static final class CloudPreset {
        @NonNull public final String id;
        @NonNull public final String label;
        @NonNull public final String baseUrl;
        @NonNull public final String defaultModel;
        @NonNull public final String apiKeyPortalUrl;
        @NonNull public final String shortPortalName;
        @NonNull public final List<String> envVarNames;
        @NonNull public final List<String> keyPrefixes;

        public CloudPreset(@NonNull String id, @NonNull String label,
                           @NonNull String baseUrl, @NonNull String defaultModel,
                           @NonNull String apiKeyPortalUrl, @NonNull String shortPortalName,
                           @NonNull List<String> envVarNames, @NonNull List<String> keyPrefixes) {
            this.id = id;
            this.label = label;
            this.baseUrl = baseUrl;
            this.defaultModel = defaultModel;
            this.apiKeyPortalUrl = apiKeyPortalUrl;
            this.shortPortalName = shortPortalName;
            this.envVarNames = Collections.unmodifiableList(envVarNames);
            this.keyPrefixes = Collections.unmodifiableList(keyPrefixes);
        }
    }

    public static final class AutoFetchResult {
        @NonNull public final String providerId;
        @NonNull public final String baseUrl;
        @NonNull public final String model;
        @NonNull public final String apiKey;
        @NonNull public final String sourceLabel;

        public AutoFetchResult(@NonNull String providerId, @NonNull String baseUrl,
                               @NonNull String model, @NonNull String apiKey,
                               @NonNull String sourceLabel) {
            this.providerId = providerId;
            this.baseUrl = baseUrl;
            this.model = model;
            this.apiKey = apiKey;
            this.sourceLabel = sourceLabel;
        }
    }

    public static final class EffectiveCloudConfig {
        @NonNull public final String providerId;
        @NonNull public final String baseUrl;
        @NonNull public final String model;
        @NonNull public final String apiKey;
        @NonNull public final String sourceLabel;
        public final boolean autoFetched;

        public EffectiveCloudConfig(@NonNull String providerId, @NonNull String baseUrl,
                                    @NonNull String model, @NonNull String apiKey,
                                    @NonNull String sourceLabel, boolean autoFetched) {
            this.providerId = providerId;
            this.baseUrl = baseUrl;
            this.model = model;
            this.apiKey = apiKey;
            this.sourceLabel = sourceLabel;
            this.autoFetched = autoFetched;
        }
    }

    /** Verified direct coding &amp; reasoning GGUF model catalog downloadable straight into ~/models/. */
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
            "Full-stack coding & architecture powerhouse for high-RAM devices"
        ),
        new CatalogModel(
            "Qwen3 1.7B (Q4_K_M · Compact Reasoning)",
            "Qwen3-1.7B-Q4_K_M.gguf",
            "~1.1 GB",
            "https://huggingface.co/Qwen/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf",
            "Lightweight next-gen Qwen3 assistant for fast terminal Q&A and coding"
        ),
        new CatalogModel(
            "Qwen3 4B (Q4_K_M · Coding + Reasoning)",
            "Qwen3-4B-Q4_K_M.gguf",
            "~2.5 GB",
            "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            "Next-gen Qwen3 reasoning & coding model with crisp instruction following"
        ),
        new CatalogModel(
            "Qwen3 8B (Q4_K_M · Flagship Reasoning)",
            "Qwen3-8B-Q4_K_M.gguf",
            "~5.0 GB",
            "https://huggingface.co/Qwen/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q4_K_M.gguf",
            "High-capability 8B reasoning & full-stack developer model for 12GB+ RAM devices"
        ),
        new CatalogModel(
            "DeepSeek-R1 Distill Qwen 1.5B (Q4_K_M)",
            "DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            "~1.1 GB",
            "https://huggingface.co/bartowski/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            "Compact step-by-step reasoning & debugging model"
        ),
        new CatalogModel(
            "DeepSeek-R1 Distill Qwen 7B (Q4_K_M)",
            "DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf",
            "~4.7 GB",
            "https://huggingface.co/bartowski/DeepSeek-R1-Distill-Qwen-7B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf",
            "Deep chain-of-thought reasoning for complex debugging & scripting"
        ),
        new CatalogModel(
            "Gemma 3 1B Instruct (Q4_K_M · Ultra-Fast)",
            "google_gemma-3-1b-it-Q4_K_M.gguf",
            "~810 MB",
            "https://huggingface.co/bartowski/google_gemma-3-1b-it-GGUF/resolve/main/google_gemma-3-1b-it-Q4_K_M.gguf",
            "Google Gemma 3 1B — snappy general & terminal assistant with tiny footprint"
        ),
        new CatalogModel(
            "Gemma 3 4B Instruct (Q4_K_M · Balanced)",
            "google_gemma-3-4b-it-Q4_K_M.gguf",
            "~2.5 GB",
            "https://huggingface.co/bartowski/google_gemma-3-4b-it-GGUF/resolve/main/google_gemma-3-4b-it-Q4_K_M.gguf",
            "Google Gemma 3 4B — strong multilingual writing, Linux ops & coding helper"
        ),
        new CatalogModel(
            "Llama 3.2 3B Instruct (Q4_K_M · Meta)",
            "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            "~2.0 GB",
            "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            "Meta Llama 3.2 3B optimized for mobile edge inference"
        ),
        new CatalogModel(
            "Phi-4 Mini Instruct 3.8B (Q4_K_M · Microsoft)",
            "microsoft_Phi-4-mini-instruct-Q4_K_M.gguf",
            "~2.5 GB",
            "https://huggingface.co/bartowski/microsoft_Phi-4-mini-instruct-GGUF/resolve/main/microsoft_Phi-4-mini-instruct-Q4_K_M.gguf",
            "Dense reasoning, math & code generation in a mobile-friendly 3.8B model"
        ),
        new CatalogModel(
            "SmolLM2 1.7B Instruct (Q4_K_M · Featherweight)",
            "SmolLM2-1.7B-Instruct-Q4_K_M.gguf",
            "~1.1 GB",
            "https://huggingface.co/bartowski/SmolLM2-1.7B-Instruct-GGUF/resolve/main/SmolLM2-1.7B-Instruct-Q4_K_M.gguf",
            "Fast Hugging Face on-device assistant with low memory overhead"
        ),
        new CatalogModel(
            "Qwen2.5-Coder 0.5B Instruct (Q4_K_M · Ultra-Light)",
            "qwen2.5-coder-0.5b-instruct-q4_k_m.gguf",
            "~400 MB",
            "https://huggingface.co/Qwen/Qwen2.5-Coder-0.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-0.5b-instruct-q4_k_m.gguf",
            "Instant download, ultra-low RAM shell & quick code helper"
        )
    ));

    /** Local / LAN OpenAI-compatible &amp; Ollama AI server presets. */
    public static final List<LocalServerPreset> LOCAL_SERVER_PRESETS = Collections.unmodifiableList(Arrays.asList(
        new LocalServerPreset("ollama", "Ollama (Local · :11434)", "http://127.0.0.1:11434/v1", "qwen2.5-coder:7b", 11434, "/api/tags"),
        new LocalServerPreset("lm_studio", "LM Studio (:1234)", "http://127.0.0.1:1234/v1", "local-model", 1234, "/v1/models"),
        new LocalServerPreset("llama_ext", "External llama-server (:8080)", "http://127.0.0.1:8080/v1", "local-model", 8080, "/v1/models"),
        new LocalServerPreset("koboldcpp", "KoboldCpp (:5001)", "http://127.0.0.1:5001/v1", "koboldcpp", 5001, "/v1/models"),
        new LocalServerPreset("vllm", "vLLM / LocalAI (:8000)", "http://127.0.0.1:8000/v1", "default", 8000, "/v1/models"),
        new LocalServerPreset("jan", "Jan Local Server (:1337)", "http://127.0.0.1:1337/v1", "local-model", 1337, "/v1/models"),
        new LocalServerPreset("custom_local", "Custom Local / LAN Server", "http://192.168.1.100:11434/v1", "qwen2.5-coder", 0, "/v1/models")
    ));

    /** OpenAI-compatible Cloud AI coding presets (with official API key portal URLs &amp; auto-fetch metadata). */
    public static final List<CloudPreset> CLOUD_PRESETS = Collections.unmodifiableList(Arrays.asList(
        new CloudPreset("openai", "OpenAI (Coding)", "https://api.openai.com/v1", "gpt-4.1",
            "https://platform.openai.com/api-keys", "OpenAI",
            Collections.singletonList("OPENAI_API_KEY"), Arrays.asList("sk-proj-", "sk-svcacct-")),
        new CloudPreset("openrouter_claude", "OpenRouter · Claude Sonnet 4", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4",
            "https://openrouter.ai/settings/keys", "OpenRouter",
            Collections.singletonList("OPENROUTER_API_KEY"), Arrays.asList("sk-or-v1-", "sk-or-")),
        new CloudPreset("openrouter_qwen_coder", "OpenRouter · Qwen2.5 Coder 32B", "https://openrouter.ai/api/v1", "qwen/qwen-2.5-coder-32b-instruct",
            "https://openrouter.ai/settings/keys", "OpenRouter",
            Collections.singletonList("OPENROUTER_API_KEY"), Arrays.asList("sk-or-v1-", "sk-or-")),
        new CloudPreset("deepseek", "DeepSeek Chat (Coding)", "https://api.deepseek.com/v1", "deepseek-chat",
            "https://platform.deepseek.com/api_keys", "DeepSeek",
            Collections.singletonList("DEEPSEEK_API_KEY"), Collections.emptyList()),
        new CloudPreset("deepseek_r1", "DeepSeek Reasoner (R1)", "https://api.deepseek.com/v1", "deepseek-reasoner",
            "https://platform.deepseek.com/api_keys", "DeepSeek",
            Collections.singletonList("DEEPSEEK_API_KEY"), Collections.emptyList()),
        new CloudPreset("gemini", "Google Gemini 2.5 Pro", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-pro",
            "https://aistudio.google.com/apikey", "Gemini",
            Arrays.asList("GEMINI_API_KEY", "GOOGLE_API_KEY"), Collections.singletonList("AIza")),
        new CloudPreset("groq", "Groq Cloud (Fast)", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile",
            "https://console.groq.com/keys", "Groq",
            Collections.singletonList("GROQ_API_KEY"), Collections.singletonList("gsk_")),
        new CloudPreset("xai", "xAI Grok", "https://api.x.ai/v1", "grok-3-mini",
            "https://console.x.ai/", "xAI",
            Collections.singletonList("XAI_API_KEY"), Collections.singletonList("xai-")),
        new CloudPreset("mistral", "Mistral Codestral", "https://api.mistral.ai/v1", "codestral-latest",
            "https://console.mistral.ai/api-keys", "Mistral",
            Arrays.asList("MISTRAL_API_KEY", "CODESTRAL_API_KEY"), Collections.emptyList()),
        new CloudPreset("together", "Together AI (Coding)", "https://api.together.xyz/v1", "Qwen/Qwen2.5-Coder-32B-Instruct",
            "https://api.together.xyz/settings/api-keys", "Together AI",
            Collections.singletonList("TOGETHER_API_KEY"), Collections.emptyList()),
        new CloudPreset("cerebras", "Cerebras (Ultra-Fast)", "https://api.cerebras.ai/v1", "qwen-3-32b",
            "https://cloud.cerebras.ai/", "Cerebras",
            Collections.singletonList("CEREBRAS_API_KEY"), Collections.singletonList("csk-")),
        new CloudPreset("custom", "Custom OpenAI-Compatible Endpoint", "https://api.openai.com/v1", "gpt-4.1",
            "", "Provider",
            Arrays.asList("STUDIO_AI_API_KEY", "AI_API_KEY", "CUSTOM_AI_API_KEY"), Collections.emptyList())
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
        if (BACKEND_CLOUD.equals(mode)) return BACKEND_CLOUD;
        if (BACKEND_LOCAL_SERVER.equals(mode)) return BACKEND_LOCAL_SERVER;
        return BACKEND_LOCAL_LLAMA;
    }

    public static void setBackendMode(@NonNull Context context, @NonNull String mode) {
        String clean = BACKEND_LOCAL_LLAMA;
        if (BACKEND_CLOUD.equals(mode)) clean = BACKEND_CLOUD;
        else if (BACKEND_LOCAL_SERVER.equals(mode)) clean = BACKEND_LOCAL_SERVER;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_BACKEND_MODE, clean)
            .apply();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Local llama.cpp Settings                                                             */
    /* ------------------------------------------------------------------------------------ */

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
        int clamped = Math.max(1024, Math.min(32768, ctxSize));
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putInt(PREF_LLAMA_CTX_SIZE, clamped)
            .apply();
    }

    /** Returns raw saved thread preference: {@code 0} means Auto. */
    public static int getLlamaThreadsRaw(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getInt(PREF_LLAMA_THREADS, 0);
    }

    public static int getLlamaThreads(@NonNull Context context) {
        int raw = getLlamaThreadsRaw(context);
        if (raw > 0) return Math.max(1, Math.min(16, raw));
        return Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
    }

    public static void setLlamaThreads(@NonNull Context context, int threads) {
        int clean = threads <= 0 ? 0 : Math.max(1, Math.min(16, threads));
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putInt(PREF_LLAMA_THREADS, clean)
            .apply();
    }

    /** GPU offload layers (`-ngl`) for Vulkan-capable llama-server builds. 0 = CPU only. */
    public static int getLlamaGpuLayers(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getInt(PREF_LLAMA_GPU_LAYERS, 0);
    }

    public static void setLlamaGpuLayers(@NonNull Context context, int layers) {
        int clean = Math.max(0, Math.min(999, layers));
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putInt(PREF_LLAMA_GPU_LAYERS, clean)
            .apply();
    }

    public static float getTemperature(@NonNull Context context) {
        float t = StudioPrefsManager.getSharedPreferences(context).getFloat(PREF_TEMPERATURE, 0.6f);
        return Math.max(0.0f, Math.min(1.5f, t));
    }

    public static void setTemperature(@NonNull Context context, float temp) {
        float clamped = Math.max(0.0f, Math.min(1.5f, temp));
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putFloat(PREF_TEMPERATURE, clamped)
            .apply();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Local / LAN AI Server Settings (Ollama, LM Studio, KoboldCpp, vLLM, External LLama)  */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    public static String getLocalServerPresetId(@NonNull Context context) {
        String id = StudioPrefsManager.getSharedPreferences(context).getString(PREF_LOCAL_SERVER_PRESET, "ollama");
        return (id == null || id.trim().isEmpty()) ? "ollama" : id.trim();
    }

    @NonNull
    public static String getLocalServerUrl(@NonNull Context context) {
        String url = StudioPrefsManager.getSharedPreferences(context).getString(PREF_LOCAL_SERVER_URL, "http://127.0.0.1:11434/v1");
        return (url == null || url.trim().isEmpty()) ? "http://127.0.0.1:11434/v1" : url.trim();
    }

    @NonNull
    public static String getLocalServerModel(@NonNull Context context) {
        String m = StudioPrefsManager.getSharedPreferences(context).getString(PREF_LOCAL_SERVER_MODEL, "qwen2.5-coder:7b");
        return (m == null || m.trim().isEmpty()) ? "local-model" : m.trim();
    }

    @NonNull
    public static String getLocalServerApiKey(@NonNull Context context) {
        NativeSecretSafeStore.SafeEntry entry = NativeSecretSafeStore.findByContext(
            context, NativeSecretSafeStore.EntryType.API_KEY, SAFE_LOCAL_SERVER_KEY_CTX);
        return entry != null ? entry.secretValue : "";
    }

    public static void saveLocalServerConfig(@NonNull Context context, @NonNull String presetId,
                                             @NonNull String baseUrl, @NonNull String model,
                                             @Nullable String optionalApiKey) {
        String cleanUrl = normalizeOpenAiBaseUrl(baseUrl);
        String cleanModel = model.trim().isEmpty() ? "local-model" : model.trim();
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_LOCAL_SERVER_PRESET, presetId.trim().isEmpty() ? "custom_local" : presetId.trim())
            .putString(PREF_LOCAL_SERVER_URL, cleanUrl)
            .putString(PREF_LOCAL_SERVER_MODEL, cleanModel)
            .apply();

        if (optionalApiKey != null && !optionalApiKey.trim().isEmpty() && !optionalApiKey.trim().startsWith("••••")) {
            String key = optionalApiKey.trim();
            NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                UUID.randomUUID().toString(),
                NativeSecretSafeStore.EntryType.API_KEY,
                "Local AI Server Token (" + presetId + ")",
                key,
                SAFE_LOCAL_SERVER_KEY_CTX,
                NativeSecretSafeStore.sha256Short(key),
                System.currentTimeMillis()
            );
            NativeSecretSafeStore.upsertEntry(context, entry);
        }
    }

    @Nullable
    public static LocalServerPreset findLocalServerPreset(@Nullable String id) {
        if (id == null) return null;
        for (LocalServerPreset p : LOCAL_SERVER_PRESETS) {
            if (p.id.equalsIgnoreCase(id.trim())) return p;
        }
        return null;
    }

    @NonNull
    public static String normalizeOpenAiBaseUrl(@Nullable String rawUrl) {
        String url = rawUrl != null ? rawUrl.trim() : "";
        if (url.isEmpty()) return "http://127.0.0.1:11434/v1";
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "http://" + url;
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.endsWith("/chat/completions")) {
            url = url.substring(0, url.length() - "/chat/completions".length());
        }
        try {
            URI uri = URI.create(url);
            String path = uri.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                url = url + "/v1";
            }
        } catch (Throwable ignored) {}
        return url;
    }

    /** Returns true for loopback, RFC1918 LAN, or mDNS `.local` hosts so proxies are bypassed. */
    public static boolean isPrivateOrLocalUrl(@Nullable String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            URI uri = URI.create(url.trim());
            String host = uri.getHost();
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            if ("localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "[::1]".equals(h)
                || h.endsWith(".local") || h.endsWith(".lan") || h.startsWith("10.")
                || h.startsWith("192.168.") || h.startsWith("169.254.")) {
                return true;
            }
            if (h.startsWith("172.")) {
                String[] parts = h.split("\\.");
                if (parts.length >= 2) {
                    int second = Integer.parseInt(parts[1]);
                    return second >= 16 && second <= 31;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /* ------------------------------------------------------------------------------------ */
    /* AI Features & Copilot State                                                          */
    /* ------------------------------------------------------------------------------------ */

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
     * Returns true when the AI module is activated AND a usable AI backend is configured/loaded:
     * Cloud API key (saved or cached auto-fetched), a configured Local AI Server, or a valid local GGUF model.
     * Safe to call on the UI thread (does not scan dotfiles synchronously).
     */
    public static boolean isAiLoadedAndReady(@NonNull Context context) {
        if (!isModuleActivated(context)) return false;
        String mode = getBackendMode(context);
        if (BACKEND_CLOUD.equals(mode)) {
            return hasSavedOrCachedCloudKey(context);
        }
        if (BACKEND_LOCAL_SERVER.equals(mode)) {
            return !getLocalServerUrl(context).trim().isEmpty();
        }
        String loaded = StudioLlamaBackend.getInstance().getLoadedModelPath();
        if (loaded != null && new File(loaded).isFile()) return true;
        String active = getActiveGgufPath(context);
        if (!active.isEmpty() && new File(active).isFile()) return true;
        // If auto-fetch cloud key is enabled and already found a valid key, Copilot can still assist!
        return isAutoFetchCloudKeyEnabled(context) && hasSavedOrCachedCloudKey(context);
    }

    /** Fast non-blocking check for whether a valid Cloud API key is saved in Vault or auto-fetch cache. */
    public static boolean hasSavedOrCachedCloudKey(@NonNull Context context) {
        String saved = getCloudApiKey(context);
        if (!saved.isEmpty() && !isLikelyPlaceholderKey(saved)) return true;
        AutoFetchResult cached = sCachedAutoFetchResult;
        return isAutoFetchCloudKeyEnabled(context) && cached != null && !isLikelyPlaceholderKey(cached.apiKey);
    }

    /**
     * Runs Cloud API key auto-fetch asynchronously off the main thread so AI Copilot activates
     * automatically whenever a key exists in Secret Vault, env vars, or Termux shell dotfiles.
     */
    public static void warmAutoFetchCloudKeyAsync(@NonNull Context context, @Nullable Runnable onReady) {
        if (!isAutoFetchCloudKeyEnabled(context)) return;
        final Context appCtx = context.getApplicationContext();
        new Thread(() -> {
            try {
                EffectiveCloudConfig eff = resolveEffectiveCloudConfig(appCtx);
                if (!eff.apiKey.isEmpty() && onReady != null) {
                    onReady.run();
                }
            } catch (Throwable ignored) {}
        }, "studio-ai-autofetch").start();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Catalog Visibility                                                                   */
    /* ------------------------------------------------------------------------------------ */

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
        List<CatalogModel> visible = new ArrayList<>();
        for (CatalogModel m : MODEL_CATALOG) {
            if (!hidden.contains(m.fileName)) {
                visible.add(m);
            }
        }
        return visible;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Cloud AI Config + Auto-Fetch Cloud API Key Engine                                    */
    /* ------------------------------------------------------------------------------------ */

    @Nullable
    public static CloudPreset findCloudPreset(@Nullable String id) {
        if (id == null) return null;
        for (CloudPreset p : CLOUD_PRESETS) {
            if (p.id.equalsIgnoreCase(id.trim())) return p;
        }
        return null;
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

    public static boolean isAutoFetchCloudKeyEnabled(@NonNull Context context) {
        return StudioPrefsManager.safeGetBoolean(
            StudioPrefsManager.getSharedPreferences(context), PREF_AUTO_FETCH_CLOUD_KEY, true);
    }

    public static void setAutoFetchCloudKeyEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_AUTO_FETCH_CLOUD_KEY, enabled)
            .apply();
        invalidateAutoFetchCache();
    }

    @NonNull
    public static String getLastCloudKeySource(@NonNull Context context) {
        String src = StudioPrefsManager.getSharedPreferences(context).getString(PREF_CLOUD_KEY_SOURCE, "");
        return src != null ? src.trim() : "";
    }

    private static void setLastCloudKeySource(@NonNull Context context, @NonNull String source) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_CLOUD_KEY_SOURCE, source.trim())
            .apply();
    }

    public static void invalidateAutoFetchCache() {
        sLastAutoFetchScanMs = 0L;
        sCachedAutoFetchResult = null;
    }

    public static void saveCloudConfig(@NonNull Context context, @NonNull String providerId,
                                       @NonNull String baseUrl, @NonNull String model,
                                       @Nullable String apiKey) {
        saveCloudConfig(context, providerId, baseUrl, model, apiKey, "Secret Safe");
    }

    public static void saveCloudConfig(@NonNull Context context, @NonNull String providerId,
                                       @NonNull String baseUrl, @NonNull String model,
                                       @Nullable String apiKey, @NonNull String sourceLabel) {
        String cleanProvider = providerId.trim().isEmpty() ? "openai" : providerId.trim();
        SharedPreferences.Editor ed = StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_CLOUD_PROVIDER, cleanProvider)
            .putString(PREF_CLOUD_BASE_URL, baseUrl.trim())
            .putString(PREF_CLOUD_MODEL, model.trim());
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            ed.putString(PREF_CLOUD_KEY_SOURCE, sourceLabel);
        }
        ed.apply();

        if (apiKey != null && !apiKey.trim().isEmpty()) {
            String key = apiKey.trim();
            // Save per-provider API_KEY slot + keep legacy active slot synced for backward compatibility
            NativeSecretSafeStore.SafeEntry perProvider = new NativeSecretSafeStore.SafeEntry(
                UUID.randomUUID().toString(),
                NativeSecretSafeStore.EntryType.API_KEY,
                "AI Cloud API Key (" + cleanProvider + ")",
                key,
                SAFE_CLOUD_API_KEY_PREFIX + cleanProvider,
                NativeSecretSafeStore.sha256Short(key),
                System.currentTimeMillis()
            );
            NativeSecretSafeStore.upsertEntry(context, perProvider);

            NativeSecretSafeStore.SafeEntry legacy = new NativeSecretSafeStore.SafeEntry(
                UUID.randomUUID().toString(),
                NativeSecretSafeStore.EntryType.KEY,
                "AI Cloud API Key (" + cleanProvider + ")",
                key,
                SAFE_CLOUD_API_KEY_CTX,
                NativeSecretSafeStore.sha256Short(key),
                System.currentTimeMillis()
            );
            NativeSecretSafeStore.upsertEntry(context, legacy);
            invalidateAutoFetchCache();
        }
    }

    @NonNull
    public static String getCloudApiKey(@NonNull Context context) {
        String providerId = getCloudProviderId(context);
        NativeSecretSafeStore.SafeEntry perProvider = NativeSecretSafeStore.findByContext(
            context, NativeSecretSafeStore.EntryType.API_KEY, SAFE_CLOUD_API_KEY_PREFIX + providerId);
        if (perProvider != null && !perProvider.secretValue.trim().isEmpty()) {
            return perProvider.secretValue.trim();
        }
        NativeSecretSafeStore.SafeEntry entry = NativeSecretSafeStore.findByContext(
            context, NativeSecretSafeStore.EntryType.KEY, SAFE_CLOUD_API_KEY_CTX);
        return entry != null ? entry.secretValue.trim() : "";
    }

    /**
     * Resolves the active Cloud AI configuration, automatically fetching an API key from the
     * Secret Safe Vault, environment variables, or Termux shell dotfiles when auto-fetch is enabled.
     */
    @NonNull
    public static EffectiveCloudConfig resolveEffectiveCloudConfig(@NonNull Context context) {
        String providerId = getCloudProviderId(context);
        String baseUrl = getCloudBaseUrl(context);
        String model = getCloudModel(context);
        String savedKey = getCloudApiKey(context);
        if (!savedKey.isEmpty() && !isLikelyPlaceholderKey(savedKey)) {
            String src = getLastCloudKeySource(context);
            return new EffectiveCloudConfig(providerId, baseUrl, model, savedKey,
                src.isEmpty() ? "Secret Safe" : src, false);
        }

        if (!isAutoFetchCloudKeyEnabled(context)) {
            return new EffectiveCloudConfig(providerId, baseUrl, model, "", "", false);
        }

        long now = System.currentTimeMillis();
        AutoFetchResult cached = sCachedAutoFetchResult;
        if (cached != null && (now - sLastAutoFetchScanMs) < 15_000L) {
            return new EffectiveCloudConfig(cached.providerId, cached.baseUrl, cached.model,
                cached.apiKey, cached.sourceLabel, true);
        }

        AutoFetchResult fetched = autoFetchCloudApiKey(context, providerId, true);
        sLastAutoFetchScanMs = now;
        sCachedAutoFetchResult = fetched;
        if (fetched != null) {
            return new EffectiveCloudConfig(fetched.providerId, fetched.baseUrl, fetched.model,
                fetched.apiKey, fetched.sourceLabel, true);
        }
        return new EffectiveCloudConfig(providerId, baseUrl, model, "", "", false);
    }

    /**
     * Automatically discovers a Cloud AI API key from:
     * <ol>
     *   <li>Per-provider &amp; general entries in {@link NativeSecretSafeStore} (Secret Safe Vault)</li>
     *   <li>Process environment variables ({@code OPENAI_API_KEY}, {@code OPENROUTER_API_KEY},
     *       {@code GEMINI_API_KEY}, {@code DEEPSEEK_API_KEY}, {@code GROQ_API_KEY}, etc.)</li>
     *   <li>Termux shell dotfiles ({@code ~/.termux/ai_keys.env}, {@code ~/.termux/.env},
     *       {@code ~/.env}, {@code ~/.bashrc}, {@code ~/.zshrc}, {@code ~/.profile},
     *       {@code ~/.bash_profile}, and {@code ~/.config/&lt;provider&gt;/api_key})</li>
     * </ol>
     */
    @Nullable
    public static AutoFetchResult autoFetchCloudApiKey(@NonNull Context context,
                                                       @Nullable String preferredProviderId,
                                                       boolean persistToVault) {
        String prefId = (preferredProviderId != null && !preferredProviderId.trim().isEmpty())
            ? preferredProviderId.trim() : getCloudProviderId(context);

        AutoFetchResult bestFallback = null;

        // 1. Scan Secret Safe Vault (per-provider slot first, then all API_KEY / KEY entries)
        try {
            NativeSecretSafeStore.SafeEntry exactVault = NativeSecretSafeStore.findByContext(
                context, NativeSecretSafeStore.EntryType.API_KEY, SAFE_CLOUD_API_KEY_PREFIX + prefId);
            if (exactVault != null && !isLikelyPlaceholderKey(exactVault.secretValue)) {
                AutoFetchResult r = buildAutoFetchResult(context, prefId, exactVault.secretValue.trim(), "Vault · " + exactVault.name);
                if (persistToVault) persistAutoFetchedResult(context, r);
                return r;
            }
            List<NativeSecretSafeStore.SafeEntry> allVault = NativeSecretSafeStore.listAll(context);
            for (NativeSecretSafeStore.SafeEntry e : allVault) {
                if (e.type != NativeSecretSafeStore.EntryType.API_KEY && e.type != NativeSecretSafeStore.EntryType.KEY) {
                    continue;
                }
                if (isLikelyPlaceholderKey(e.secretValue)) continue;
                CloudPreset inferred = inferCloudPreset(e.secretValue, e.name + " " + e.contextKey);
                if (inferred == null) continue;
                AutoFetchResult candidate = buildAutoFetchResult(context, inferred.id, e.secretValue.trim(), "Vault · " + e.name);
                if (inferred.id.equalsIgnoreCase(prefId)) {
                    if (persistToVault) persistAutoFetchedResult(context, candidate);
                    return candidate;
                }
                if (bestFallback == null) bestFallback = candidate;
            }
        } catch (Throwable ignored) {}

        // 2. Scan process environment variables
        try {
            Map<String, String> env = System.getenv();
            AutoFetchResult envMatch = matchKeyMapToPreset(context, env, prefId, "Env");
            if (envMatch != null) {
                if (envMatch.providerId.equalsIgnoreCase(prefId)) {
                    if (persistToVault) persistAutoFetchedResult(context, envMatch);
                    return envMatch;
                }
                if (bestFallback == null) bestFallback = envMatch;
            }
        } catch (Throwable ignored) {}

        // 3. Scan Termux shell dotfiles & ~/.config/<provider>/api_key
        String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
        File[] envFiles = new File[] {
            new File(home, ".termux/ai_keys.env"),
            new File(home, ".termux/.env"),
            new File(home, ".env"),
            new File(home, ".bashrc"),
            new File(home, ".zshrc"),
            new File(home, ".profile"),
            new File(home, ".bash_profile")
        };
        for (File f : envFiles) {
            if (!f.isFile() || !f.canRead() || f.length() <= 0 || f.length() > 512 * 1024) continue;
            String content = readSmallTextFile(f);
            if (content.isEmpty()) continue;
            Map<String, String> parsed = parseEnvKeyValues(content);
            if (parsed.isEmpty()) continue;
            String shortPath = f.getAbsolutePath().startsWith(home)
                ? "~" + f.getAbsolutePath().substring(home.length())
                : f.getName();
            AutoFetchResult fileMatch = matchKeyMapToPreset(context, parsed, prefId, shortPath);
            if (fileMatch != null) {
                if (fileMatch.providerId.equalsIgnoreCase(prefId)) {
                    if (persistToVault) persistAutoFetchedResult(context, fileMatch);
                    return fileMatch;
                }
                if (bestFallback == null) bestFallback = fileMatch;
            }
        }

        // 4. Scan ~/.config/<provider>/api_key raw key files
        String[][] configKeyFiles = new String[][] {
            { "openai", ".config/openai/api_key" },
            { "openrouter_claude", ".config/openrouter/api_key" },
            { "deepseek", ".config/deepseek/api_key" },
            { "gemini", ".config/gemini/api_key" },
            { "groq", ".config/groq/api_key" },
            { "xai", ".config/xai/api_key" },
            { "mistral", ".config/mistral/api_key" },
            { "together", ".config/together/api_key" },
            { "cerebras", ".config/cerebras/api_key" }
        };
        for (String[] spec : configKeyFiles) {
            File f = new File(home, spec[1]);
            if (!f.isFile() || !f.canRead() || f.length() <= 0 || f.length() > 4096) continue;
            String raw = readSmallTextFile(f).trim();
            int nl = raw.indexOf('\n');
            if (nl > 0) raw = raw.substring(0, nl).trim();
            if (isLikelyPlaceholderKey(raw)) continue;
            AutoFetchResult candidate = buildAutoFetchResult(context, spec[0], raw, "~/" + spec[1]);
            if (spec[0].equalsIgnoreCase(prefId)) {
                if (persistToVault) persistAutoFetchedResult(context, candidate);
                return candidate;
            }
            if (bestFallback == null) bestFallback = candidate;
        }

        if (bestFallback != null && persistToVault) {
            persistAutoFetchedResult(context, bestFallback);
        }
        return bestFallback;
    }

    @Nullable
    private static AutoFetchResult matchKeyMapToPreset(@NonNull Context context,
                                                       @NonNull Map<String, String> kv,
                                                       @NonNull String prefId,
                                                       @NonNull String sourcePrefix) {
        AutoFetchResult fallback = null;
        // Prefer exact env vars for the preferred provider first
        CloudPreset prefPreset = findCloudPreset(prefId);
        if (prefPreset != null) {
            for (String varName : prefPreset.envVarNames) {
                String val = kv.get(varName);
                if (val != null && !isLikelyPlaceholderKey(val)) {
                    return buildAutoFetchResult(context, prefPreset.id, val.trim(), sourcePrefix + " (" + varName + ")");
                }
            }
        }
        // Otherwise check all known Cloud AI presets
        for (CloudPreset preset : CLOUD_PRESETS) {
            for (String varName : preset.envVarNames) {
                String val = kv.get(varName);
                if (val != null && !isLikelyPlaceholderKey(val)) {
                    CloudPreset byPrefix = inferCloudPreset(val, varName);
                    String resolvedId = byPrefix != null ? byPrefix.id : preset.id;
                    AutoFetchResult candidate = buildAutoFetchResult(context, resolvedId, val.trim(), sourcePrefix + " (" + varName + ")");
                    if (resolvedId.equalsIgnoreCase(prefId)) return candidate;
                    if (fallback == null) fallback = candidate;
                }
            }
        }
        return fallback;
    }

    @NonNull
    private static AutoFetchResult buildAutoFetchResult(@NonNull Context context,
                                                        @NonNull String providerId,
                                                        @NonNull String apiKey,
                                                        @NonNull String sourceLabel) {
        CloudPreset preset = findCloudPreset(providerId);
        String currentProvider = getCloudProviderId(context);
        String baseUrl;
        String model;
        if (providerId.equalsIgnoreCase(currentProvider) && !getCloudBaseUrl(context).isEmpty()) {
            baseUrl = getCloudBaseUrl(context);
            model = getCloudModel(context);
        } else if (preset != null) {
            baseUrl = preset.baseUrl;
            model = preset.defaultModel;
        } else {
            baseUrl = getCloudBaseUrl(context);
            model = getCloudModel(context);
        }
        return new AutoFetchResult(providerId, baseUrl, model, apiKey, sourceLabel);
    }

    private static void persistAutoFetchedResult(@NonNull Context context, @NonNull AutoFetchResult result) {
        saveCloudConfig(context, result.providerId, result.baseUrl, result.model, result.apiKey, result.sourceLabel);
        setLastCloudKeySource(context, result.sourceLabel);
    }

    /**
     * Parses shell export / dotenv lines ({@code export KEY="val"}, {@code KEY='val'}, {@code KEY=val})
     * into an ordered map. Pure JVM helper for easy unit testing.
     */
    @NonNull
    public static Map<String, String> parseEnvKeyValues(@Nullable String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null || text.isEmpty()) return out;
        String[] lines = text.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("export ")) {
                line = line.substring(7).trim();
            } else if (line.startsWith("set -gx ") || line.startsWith("set -x ")) {
                // Fish shell style: set -gx OPENAI_API_KEY "sk-..."
                String rest = line.startsWith("set -gx ") ? line.substring(8).trim() : line.substring(7).trim();
                int sp = rest.indexOf(' ');
                if (sp > 0) {
                    String key = rest.substring(0, sp).trim();
                    String val = stripQuotesAndComments(rest.substring(sp + 1).trim());
                    if (isValidEnvKeyName(key) && !val.isEmpty()) out.put(key, val);
                }
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            if (!isValidEnvKeyName(key)) continue;
            String val = stripQuotesAndComments(line.substring(eq + 1).trim());
            if (!val.isEmpty()) {
                out.put(key, val);
            }
        }
        return out;
    }

    private static boolean isValidEnvKeyName(@NonNull String key) {
        if (key.isEmpty()) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_'
                || (i > 0 && c >= '0' && c <= '9');
            if (!ok) return false;
        }
        return true;
    }

    @NonNull
    private static String stripQuotesAndComments(@NonNull String raw) {
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("\"")) {
            int end = s.indexOf('"', 1);
            return end > 0 ? s.substring(1, end).trim() : s.substring(1).trim();
        }
        if (s.startsWith("'")) {
            int end = s.indexOf('\'', 1);
            return end > 0 ? s.substring(1, end).trim() : s.substring(1).trim();
        }
        int hash = s.indexOf(" #");
        if (hash >= 0) s = s.substring(0, hash);
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi);
        return s.trim();
    }

    /** Rejects empty strings, masked UI placeholders, and obvious sample/dummy tokens. */
    public static boolean isLikelyPlaceholderKey(@Nullable String rawKey) {
        if (rawKey == null) return true;
        String k = rawKey.trim();
        if (k.length() < 12) return true;
        if (k.startsWith("••••") || k.contains(" ") || k.contains("\t") || k.contains("\n")) return true;
        if (k.startsWith("$") || k.startsWith("<") || k.endsWith(">")) return true;
        String lower = k.toLowerCase(Locale.ROOT);
        return lower.contains("your_api_key")
            || lower.contains("your-api-key")
            || lower.contains("replace_me")
            || lower.contains("changeme")
            || lower.contains("placeholder")
            || lower.contains("sk-xxxx")
            || lower.contains("api_key_here")
            || lower.equals("none")
            || lower.equals("null");
    }

    /** Infers the matching {@link CloudPreset} from a token's known prefix or variable/title hint. */
    @Nullable
    public static CloudPreset inferCloudPreset(@Nullable String apiKey, @Nullable String varOrNameHint) {
        String key = apiKey != null ? apiKey.trim() : "";
        if (!key.isEmpty()) {
            for (CloudPreset preset : CLOUD_PRESETS) {
                for (String prefix : preset.keyPrefixes) {
                    if (!prefix.isEmpty() && key.startsWith(prefix)) {
                        return preset;
                    }
                }
            }
        }
        String hint = varOrNameHint != null ? varOrNameHint.toUpperCase(Locale.ROOT) : "";
        if (!hint.isEmpty()) {
            if (hint.contains("OPENROUTER")) return findCloudPreset("openrouter_claude");
            if (hint.contains("DEEPSEEK")) return findCloudPreset("deepseek");
            if (hint.contains("GEMINI") || hint.contains("GOOGLE_API")) return findCloudPreset("gemini");
            if (hint.contains("GROQ")) return findCloudPreset("groq");
            if (hint.contains("XAI") || hint.contains("GROK")) return findCloudPreset("xai");
            if (hint.contains("MISTRAL") || hint.contains("CODESTRAL")) return findCloudPreset("mistral");
            if (hint.contains("TOGETHER")) return findCloudPreset("together");
            if (hint.contains("CEREBRAS")) return findCloudPreset("cerebras");
            if (hint.contains("OPENAI")) return findCloudPreset("openai");
            if (hint.contains("STUDIO_AI") || hint.contains("AI_API_KEY")) return findCloudPreset("custom");
        }
        if (key.startsWith("sk-") && key.length() >= 20) {
            return findCloudPreset("openai");
        }
        return null;
    }

    /**
     * Resolves the official API Key management web page for the currently selected Cloud model,
     * Base URL, or preset so users can jump straight to creating/copying their key.
     */
    @NonNull
    public static String resolveApiKeyPortalUrl(@Nullable String providerId,
                                                @Nullable String baseUrl,
                                                @Nullable String modelId) {
        CloudPreset matched = resolvePresetByContext(providerId, baseUrl, modelId);
        if (matched != null && !matched.apiKeyPortalUrl.isEmpty()) {
            return matched.apiKeyPortalUrl;
        }
        // Custom endpoint fallback: open the host origin of the configured Base URL
        if (baseUrl != null && !baseUrl.trim().isEmpty()) {
            try {
                String normalized = baseUrl.trim();
                if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
                    normalized = "https://" + normalized;
                }
                URI uri = URI.create(normalized);
                if (uri.getScheme() != null && uri.getHost() != null) {
                    int port = uri.getPort();
                    return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "");
                }
            } catch (Throwable ignored) {}
        }
        return "https://platform.openai.com/api-keys";
    }

    /** Returns a concise provider label (e.g. "OpenAI", "Gemini", "OpenRouter") for button text. */
    @NonNull
    public static String resolvePortalDisplayName(@Nullable String providerId,
                                                  @Nullable String baseUrl,
                                                  @Nullable String modelId) {
        CloudPreset matched = resolvePresetByContext(providerId, baseUrl, modelId);
        if (matched != null && !matched.shortPortalName.isEmpty()) {
            return matched.shortPortalName;
        }
        return "Provider";
    }

    @Nullable
    private static CloudPreset resolvePresetByContext(@Nullable String providerId,
                                                      @Nullable String baseUrl,
                                                      @Nullable String modelId) {
        // 1. Match by Base URL host first (most accurate if user edited Base URL directly)
        if (baseUrl != null && !baseUrl.trim().isEmpty()) {
            String u = baseUrl.trim().toLowerCase(Locale.ROOT);
            if (u.contains("openrouter.ai")) return findCloudPreset("openrouter_claude");
            if (u.contains("deepseek.com")) return findCloudPreset("deepseek");
            if (u.contains("generativelanguage.googleapis.com") || u.contains("aistudio.google.com")) return findCloudPreset("gemini");
            if (u.contains("api.groq.com") || u.contains("console.groq.com")) return findCloudPreset("groq");
            if (u.contains("api.x.ai") || u.contains("console.x.ai")) return findCloudPreset("xai");
            if (u.contains("mistral.ai")) return findCloudPreset("mistral");
            if (u.contains("together.xyz")) return findCloudPreset("together");
            if (u.contains("cerebras.ai")) return findCloudPreset("cerebras");
            if (u.contains("api.openai.com") || u.contains("platform.openai.com")) return findCloudPreset("openai");
            if (u.contains("anthropic.com")) {
                return new CloudPreset("anthropic", "Anthropic Claude", "https://api.anthropic.com/v1", "claude-sonnet-4",
                    "https://console.anthropic.com/settings/keys", "Anthropic",
                    Collections.singletonList("ANTHROPIC_API_KEY"), Collections.singletonList("sk-ant-"));
            }
        }
        // 2. Match by explicit preset ID (unless "custom")
        if (providerId != null && !providerId.trim().isEmpty() && !"custom".equalsIgnoreCase(providerId.trim())) {
            CloudPreset preset = findCloudPreset(providerId);
            if (preset != null) return preset;
        }
        // 3. Match by Model ID hint
        if (modelId != null && !modelId.trim().isEmpty()) {
            String m = modelId.trim().toLowerCase(Locale.ROOT);
            if (m.contains("anthropic/") || m.contains("qwen/")) return findCloudPreset("openrouter_claude");
            if (m.startsWith("gemini")) return findCloudPreset("gemini");
            if (m.startsWith("deepseek")) return findCloudPreset("deepseek");
            if (m.startsWith("grok")) return findCloudPreset("xai");
            if (m.contains("codestral") || m.contains("mistral")) return findCloudPreset("mistral");
            if (m.startsWith("gpt-") || m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")) return findCloudPreset("openai");
            if (m.contains("claude")) {
                return new CloudPreset("anthropic", "Anthropic Claude", "https://api.anthropic.com/v1", modelId.trim(),
                    "https://console.anthropic.com/settings/keys", "Anthropic",
                    Collections.singletonList("ANTHROPIC_API_KEY"), Collections.singletonList("sk-ant-"));
            }
        }
        return findCloudPreset(providerId);
    }

    /**
     * Strict validator for auto-capturing a copied API key from the clipboard right after returning
     * from a provider's API key portal page (rejects URLs, prose, and short strings).
     */
    public static boolean looksLikeCopiedApiKey(@Nullable String rawText, @Nullable String providerId) {
        if (rawText == null) return false;
        String s = rawText.trim();
        if (isLikelyPlaceholderKey(s)) return false;
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")) return false;
        if (s.length() > 256) return false;
        // Known provider prefix is an immediate strong match
        if (inferCloudPreset(s, null) != null) return true;
        // Otherwise require >= 24 URL-safe/token characters with mixed alphanumerics (typical API key)
        if (s.length() < 24) return false;
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) hasLetter = true;
            if (c >= '0' && c <= '9') hasDigit = true;
        }
        return hasLetter && hasDigit;
    }

    @NonNull
    private static String readSmallTextFile(@NonNull File file) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            int count = 0;
            while ((line = br.readLine()) != null && count < 4000) {
                sb.append(line).append('\n');
                count++;
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    /* ------------------------------------------------------------------------------------ */
    /* System Prompt & Display Labels                                                       */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    public static String getDefaultSystemPrompt(@NonNull Context context) {
        return "You are " + getAiName(context) + ", an expert coding, Linux, remote server (SSH/SFTP), and Android Termux Studio terminal AI assistant. "
            + "You receive live visibility into the user's active terminal screen, active environment (Termux Native, PRoot Linux distro, or remote SSH server), "
            + "actually installed commands/packages, and built-in Termux Studio CLI tools (such as "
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
        String mode = getBackendMode(context);
        if (BACKEND_CLOUD.equals(mode)) {
            return "Cloud · " + getCloudModel(context);
        }
        if (BACKEND_LOCAL_SERVER.equals(mode)) {
            LocalServerPreset preset = findLocalServerPreset(getLocalServerPresetId(context));
            String prefix = preset != null && !"custom_local".equals(preset.id)
                ? preset.label.split("\\(")[0].trim() : "Local Server";
            return prefix + " · " + getLocalServerModel(context);
        }
        String path = getActiveGgufPath(context);
        if (path.isEmpty() || !new File(path).isFile()) return "LLama · No GGUF loaded";
        return "LLama · " + new File(path).getName();
    }
}
