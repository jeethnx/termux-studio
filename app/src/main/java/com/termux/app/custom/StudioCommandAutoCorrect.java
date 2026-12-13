package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Toggleable command-aware input auto-correct module for interactive Termux shells.
 * <p>
 * Installs {@code $PREFIX/etc/termux-studio/studio_autocorrect.sh} and controls it live via
 * {@code $PREFIX/etc/.studio_autocorrect_enabled} so toggling in Settings takes effect immediately
 * across existing and new sessions without restarting Termux.
 * <p>
 * When enabled:
 * <ul>
 *   <li>Enables {@code shopt -s cdspell} for directory typo correction.</li>
 *   <li>Intercepts unknown commands in {@code command_not_found_handle}, scans all commands currently
 *       available in {@code $PATH}, builtins, functions, and aliases ({@code compgen -c}) using a
 *       zero-fork {@code awk} Damerau-Levenshtein matcher (preferring {@code $PREFIX/bin} tools).</li>
 *   <li><b>Destructive-command safety guard:</b> Never silently auto-executes high-impact commands
 *       ({@code rm}, {@code rmdir}, {@code dd}, {@code mkfs}, {@code shred}, {@code kill},
 *       {@code killall}, {@code pkill}, {@code mv}, {@code chmod}, {@code chown}, {@code reboot},
 *       {@code shutdown}, {@code truncate}, {@code fdisk}) — prints a suggestion instead.</li>
 *   <li>Auto-corrects common {@code pkg}, {@code apt}, and {@code git} subcommand typos while
 *       respecting custom {@code git} aliases ({@code git config --get alias.<name>}).</li>
 * </ul>
 */
public final class StudioCommandAutoCorrect {

    private static final String LOG_TAG = "StudioCommandAutoCorrect";
    public static final String PREF_KEY = "studio_command_autocorrect";
    private static final String FLAG_FILE = "etc/.studio_autocorrect_enabled";
    private static final String SCRIPT_REL_PATH = "etc/termux-studio/studio_autocorrect.sh";
    private static final String LEGACY_PROFILE_D_SCRIPT = "etc/profile.d/studio_autocorrect.sh";

    private StudioCommandAutoCorrect() {}

    public static boolean isEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_KEY, true);
    }

    public static void setEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit().putBoolean(PREF_KEY, enabled).apply();
        syncToPrefix(context);
    }

    /** Ensures the shell hook script and live toggle flag exist in {@code $PREFIX}. */
    public static void syncToPrefix(@NonNull Context context) {
        try {
            File prefixDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            if (!new File(prefixDir, "bin/bash").exists()) return;

            File flag = new File(prefixDir, FLAG_FILE);
            File flagParent = flag.getParentFile();
            if (flagParent != null && !flagParent.exists()) flagParent.mkdirs();

            boolean enabled = isEnabled(context);
            if (enabled) {
                if (!flag.exists()) {
                    StudioBridgeSupport.writeFile(flag, "1\n".getBytes(StandardCharsets.UTF_8), 0644);
                }
            } else {
                if (flag.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    flag.delete();
                }
            }

            File scriptFile = new File(prefixDir, SCRIPT_REL_PATH);
            File scriptParent = scriptFile.getParentFile();
            if (scriptParent != null && !scriptParent.exists()) scriptParent.mkdirs();

            String script = buildAutoCorrectShellScript();
            StudioBridgeSupport.writeFile(scriptFile, script.getBytes(StandardCharsets.UTF_8), 0644);
            // Clean up legacy profile.d copy so POSIX sh/dash/zsh shells never parse bash-only syntax
            // and bash never double-sources the hook.
            File legacyFile = new File(prefixDir, LEGACY_PROFILE_D_SCRIPT);
            if (legacyFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                legacyFile.delete();
            }
            StudioEnvironmentBridge.syncAutoCorrectFlagFile(context);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed syncing command auto-correct hook: " + t.getMessage());
        }
    }

    @NonNull
    static String buildAutoCorrectShellScript() {
        return "# Termux Studio Command-Aware Input Auto-Correct Module\n"
            + "# Controlled live by Settings -> Command Input Auto-Correct\n"
            + "[ -n \"${BASH_VERSION:-}\" ] || return 0\n"
            + "_studio_ac_flag=\"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}/etc/.studio_autocorrect_enabled\"\n"
            + "if [ -f \"$_studio_ac_flag\" ]; then\n"
            + "    shopt -s cdspell 2>/dev/null || true\n"
            + "fi\n\n"
            + "_studio_is_destructive_cmd() {\n"
            + "    case \"$1\" in\n"
            + "        rm|rmdir|dd|mkfs|mkfs.*|shred|wipe|kill|killall|pkill|mv|chmod|chown|chgrp|reboot|shutdown|halt|poweroff|truncate|fdisk|parted|format) return 0 ;;\n"
            + "        *) return 1 ;;\n"
            + "    esac\n"
            + "}\n\n"
            + "_studio_find_closest_cmd() {\n"
            + "    local typed=\"$1\"\n"
            + "    local prefix_bin=\"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}/bin\"\n"
            + "    awk -v t=\"$typed\" '\n"
            + "    function dlev(a, b,    la, lb, i, j, cost, d, v1, v2, v3) {\n"
            + "        la = length(a); lb = length(b)\n"
            + "        if (la == 0) return lb\n"
            + "        if (lb == 0) return la\n"
            + "        if ((la - lb > 2) || (lb - la > 2)) return 99\n"
            + "        for (i = 0; i <= la; i++) d[i, 0] = i\n"
            + "        for (j = 0; j <= lb; j++) d[0, j] = j\n"
            + "        for (i = 1; i <= la; i++) {\n"
            + "            ca = substr(a, i, 1)\n"
            + "            for (j = 1; j <= lb; j++) {\n"
            + "                cb = substr(b, j, 1)\n"
            + "                cost = (ca == cb) ? 0 : 1\n"
            + "                v1 = d[i-1, j] + 1\n"
            + "                v2 = d[i, j-1] + 1\n"
            + "                v3 = d[i-1, j-1] + cost\n"
            + "                m = (v1 < v2) ? v1 : v2\n"
            + "                if (v3 < m) m = v3\n"
            + "                if (i > 1 && j > 1 && ca == substr(b, j-1, 1) && substr(a, i-1, 1) == cb) {\n"
            + "                    tr = d[i-2, j-2] + 1\n"
            + "                    if (tr < m) m = tr\n"
            + "                }\n"
            + "                d[i, j] = m\n"
            + "            }\n"
            + "        }\n"
            + "        return d[la, lb]\n"
            + "    }\n"
            + "    BEGIN {\n"
            + "        lt = length(t)\n"
            + "        maxd = (lt <= 4) ? 1 : 2\n"
            + "        best = \"\"; bestScore = 999\n"
            + "    }\n"
            + "    FNR == NR { pbin[$0] = 1; next }\n"
            + "    {\n"
            + "        cand = $0\n"
            + "        if (cand == \"\" || cand == t) next\n"
            + "        lc = length(cand)\n"
            + "        if (lc < 2) next\n"
            + "        dist = dlev(t, cand)\n"
            + "        if (dist <= maxd) {\n"
            + "            score = dist * 10\n"
            + "            if (substr(cand, 1, 1) != substr(t, 1, 1)) score += 1\n"
            + "            if (cand in pbin) score -= 2\n"
            + "            if (score < bestScore) {\n"
            + "                bestScore = score\n"
            + "                best = cand\n"
            + "            }\n"
            + "        }\n"
            + "    }\n"
            + "    END { if (best != \"\") print best }\n"
            + "    ' <(ls -1 \"$prefix_bin\" 2>/dev/null) <(compgen -c 2>/dev/null | sort -u)\n"
            + "}\n\n"
            + "_studio_find_closest_word() {\n"
            + "    local typed=\"$1\"; shift\n"
            + "    printf '%s\\n' \"$@\" | awk -v t=\"$typed\" '\n"
            + "    function dlev(a, b,    la, lb, i, j, cost, d, v1, v2, v3) {\n"
            + "        la = length(a); lb = length(b)\n"
            + "        if ((la - lb > 2) || (lb - la > 2)) return 99\n"
            + "        for (i = 0; i <= la; i++) d[i, 0] = i\n"
            + "        for (j = 0; j <= lb; j++) d[0, j] = j\n"
            + "        for (i = 1; i <= la; i++) {\n"
            + "            ca = substr(a, i, 1)\n"
            + "            for (j = 1; j <= lb; j++) {\n"
            + "                cb = substr(b, j, 1)\n"
            + "                cost = (ca == cb) ? 0 : 1\n"
            + "                v1 = d[i-1, j] + 1; v2 = d[i, j-1] + 1; v3 = d[i-1, j-1] + cost\n"
            + "                m = (v1 < v2) ? v1 : v2; if (v3 < m) m = v3\n"
            + "                if (i > 1 && j > 1 && ca == substr(b, j-1, 1) && substr(a, i-1, 1) == cb) {\n"
            + "                    tr = d[i-2, j-2] + 1; if (tr < m) m = tr\n"
            + "                }\n"
            + "                d[i, j] = m\n"
            + "            }\n"
            + "        }\n"
            + "        return d[la, lb]\n"
            + "    }\n"
            + "    BEGIN { best = \"\"; bestD = (length(t) <= 4) ? 1 : 2 }\n"
            + "    {\n"
            + "        if ($0 == t) { best = t; bestD = 0; exit }\n"
            + "        dist = dlev(t, $0)\n"
            + "        if (dist <= bestD) { bestD = dist; best = $0 }\n"
            + "    }\n"
            + "    END { if (best != \"\" && best != t) print best }\n"
            + "    '\n"
            + "}\n\n"
            + "pkg() {\n"
            + "    if [[ $- == *i* ]] && [ -f \"$_studio_ac_flag\" ] && [ $# -ge 1 ] && [[ \"$1\" != -* ]]; then\n"
            + "        case \"$1\" in\n"
            + "            autoclean|clean|files|install|list-all|list-installed|reinstall|search|show|uninstall|remove|upgrade|update|up|in|un|rm|sh|se|f) ;;\n"
            + "            *)\n"
            + "                local fix\n"
            + "                fix=$(_studio_find_closest_word \"$1\" install uninstall remove upgrade update search show list-installed list-all clean autoclean reinstall files)\n"
            + "                if [ -n \"$fix\" ]; then\n"
            + "                    printf '\\033[90m[auto-correct]\\033[0m pkg %s \\xe2\\x86\\x92 pkg %s\\n' \"$1\" \"$fix\" >&2\n"
            + "                    shift\n"
            + "                    command pkg \"$fix\" \"$@\"\n"
            + "                    return $?\n"
            + "                fi ;;\n"
            + "        esac\n"
            + "    fi\n"
            + "    command pkg \"$@\"\n"
            + "}\n\n"
            + "apt() {\n"
            + "    if [[ $- == *i* ]] && [ -f \"$_studio_ac_flag\" ] && [ $# -ge 1 ] && [[ \"$1\" != -* ]]; then\n"
            + "        case \"$1\" in\n"
            + "            autoclean|autoremove|clean|dist-upgrade|edit-sources|full-upgrade|install|list|policy|purge|reinstall|remove|satisfy|search|show|upgrade|update) ;;\n"
            + "            *)\n"
            + "                local fix\n"
            + "                fix=$(_studio_find_closest_word \"$1\" install remove purge upgrade full-upgrade update search show list autoremove autoclean clean reinstall)\n"
            + "                if [ -n \"$fix\" ]; then\n"
            + "                    printf '\\033[90m[auto-correct]\\033[0m apt %s \\xe2\\x86\\x92 apt %s\\n' \"$1\" \"$fix\" >&2\n"
            + "                    shift\n"
            + "                    command apt \"$fix\" \"$@\"\n"
            + "                    return $?\n"
            + "                fi ;;\n"
            + "        esac\n"
            + "    fi\n"
            + "    command apt \"$@\"\n"
            + "}\n\n"
            + "git() {\n"
            + "    if [[ $- == *i* ]] && [ -f \"$_studio_ac_flag\" ] && [ $# -ge 1 ] && [[ \"$1\" != -* ]]; then\n"
            + "        case \"$1\" in\n"
            + "            add|am|apply|archive|bisect|blame|branch|bundle|checkout|cherry-pick|clean|clone|commit|config|describe|diff|fetch|format-patch|gc|grep|help|init|log|ls-files|merge|mv|notes|pull|push|rebase|reflog|remote|reset|restore|revert|rm|shortlog|show|sparse-checkout|stash|status|submodule|switch|tag|worktree) ;;\n"
            + "            *)\n"
            + "                if ! command git config --get \"alias.$1\" >/dev/null 2>&1; then\n"
            + "                    local fix\n"
            + "                    fix=$(_studio_find_closest_word \"$1\" status commit push pull clone fetch checkout branch merge rebase diff log add reset stash switch restore init remote tag show clean cherry-pick config blame)\n"
            + "                    if [ -n \"$fix\" ]; then\n"
            + "                        printf '\\033[90m[auto-correct]\\033[0m git %s \\xe2\\x86\\x92 git %s\\n' \"$1\" \"$fix\" >&2\n"
            + "                        shift\n"
            + "                        command git \"$fix\" \"$@\"\n"
            + "                        return $?\n"
            + "                    fi\n"
            + "                fi ;;\n"
            + "        esac\n"
            + "    fi\n"
            + "    command git \"$@\"\n"
            + "}\n\n"
            + "command_not_found_handle() {\n"
            + "    local typed=\"$1\"\n"
            + "    if [[ $- == *i* ]] && [ -f \"$_studio_ac_flag\" ] && [ -n \"$typed\" ] && [[ \"$typed\" != */* ]]; then\n"
            + "        if [ \"$typed\" = \"cd..\" ]; then\n"
            + "            printf '\\033[90m[auto-correct]\\033[0m cd.. \\xe2\\x86\\x92 cd ..\\n' >&2\n"
            + "            cd .. || return 1\n"
            + "            return 0\n"
            + "        fi\n"
            + "        local match\n"
            + "        match=$(_studio_find_closest_cmd \"$typed\")\n"
            + "        if [ -n \"$match\" ]; then\n"
            + "            if _studio_is_destructive_cmd \"$match\"; then\n"
            + "                printf '\\033[33m[auto-correct]\\033[0m did you mean \\033[1m%s\\033[0m? (not auto-executed for safety)\\n' \"$match\" >&2\n"
            + "                return 127\n"
            + "            fi\n"
            + "            printf '\\033[90m[auto-correct]\\033[0m %s \\xe2\\x86\\x92 %s\\n' \"$typed\" \"$match\" >&2\n"
            + "            shift\n"
            + "            \"$match\" \"$@\"\n"
            + "            return $?\n"
            + "        fi\n"
            + "    fi\n"
            + "    if [ -x \"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}/libexec/termux/command-not-found\" ]; then\n"
            + "        \"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}/libexec/termux/command-not-found\" \"$typed\"\n"
            + "    else\n"
            + "        printf 'bash: %s: command not found\\n' \"$typed\" >&2\n"
            + "    fi\n"
            + "    return 127\n"
            + "}\n";
    }
}
