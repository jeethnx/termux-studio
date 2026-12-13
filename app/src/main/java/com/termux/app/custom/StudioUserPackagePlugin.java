package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class StudioUserPackagePlugin {

    private static final String LOG_TAG = "StudioUserPackagePlugin";
    public static final Pattern PKG_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9+.-]+$");

    private static final Set<String> DEFAULT_CORE_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "apt", "bash", "bzip2", "ca-certificates", "coreutils", "curl", "dash", "diffutils",
        "dos2unix", "dpkg", "ed", "findutils", "gawk", "gpgv", "grep", "gzip", "inetutils",
        "less", "libcurl", "libngtcp2", "libnghttp3", "libnghttp2", "lsof", "nano", "ncurses",
        "ncurses-utils", "net-tools", "openssl", "patch", "procps", "psmisc", "readline", "sed",
        "tar", "termux-am", "termux-am-socket", "termux-exec", "termux-keyring", "termux-licenses",
        "termux-tools", "unbound", "unzip", "util-linux", "xz-utils", "zip", "zlib", "zstd",
        "pv", "moreutils", "tree", "file", "which", "man", "libarchive", "p7zip", "pigz", "pbzip2", "pixz", "lz4", "brotli", "cpio"
    )));

    private static final Set<String> DEFAULT_DEV_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "python", "python-pip", "python-setuptools", "python-tkinter", "nodejs-lts", "clang", "cmake", "make",
        "ninja", "pkg-config", "autoconf", "automake", "binutils", "git", "gh", "sqlite", "jq", "yq",
        "gdb", "valgrind", "strace", "ltrace", "golang", "rust", "cargo", "ruby", "perl", "php", "lua54",
        "openjdk-17", "kotlin", "m4", "bison", "flex", "gettext", "libtool", "patchutils", "subversion",
        "mercurial", "doxygen", "ctags", "cscope", "shellcheck", "swig", "meson"
    )));

    private static final Set<String> DEFAULT_CLI_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "zsh", "fish", "micro", "vim", "neovim", "emacs", "tmux", "screen", "ripgrep", "fd", "fzf", "bat",
        "eza", "htop", "btop", "glances", "ncdu", "fastfetch", "neofetch", "rsync", "openssh", "wget", "aria2",
        "axel", "curlftpfs", "rclone", "restic", "duf", "dust", "procs", "sd", "choose", "delta", "lazygit",
        "yazi", "ranger", "mc", "nnn"
    )));

    private static final Set<String> DEFAULT_TOR_PRIVACY_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "tor", "torsocks", "obfs4proxy", "nyx", "privoxy", "dnscrypt-proxy", "proxychains-ng",
        "wireguard-tools", "iproute2", "dnsutils", "nmap", "netcat-openbsd", "socat", "openssl-tool",
        "mtr", "traceroute", "whois", "tcpdump", "wireshark-cli", "tshark", "iperf3", "ethtool",
        "bridge-utils", "mptcpd", "masscan", "nikto", "hydra", "sqlmap", "john", "hashcat",
        "aircrack-ng", "snmp", "nghttp2", "httpie", "curlie"
    )));

    private static final Set<String> DEFAULT_ANDROID_PROOT_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "termux-api", "proot", "proot-distro", "android-tools"
    )));

    private static final Set<String> DEFAULT_GUI_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "xkeyboard-config", "xorg-xauth", "xfce4", "xfce4-terminal", "dbus", "mesa", "virglrenderer-android", "pulseaudio"
    )));

    private static final Set<String> DEFAULT_EXTRA_UTILITIES_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "libffi", "libxml2", "libxslt", "libyaml", "libzmq", "libev", "libuv", "libevent",
        "openjpeg", "libjpeg-turbo", "libpng", "webp", "optipng", "pngquant", "gifsicle", "ffmpeg",
        "sox", "flac", "opus-tools", "lame", "mpv", "graphviz", "imagemagick", "poppler", "tesseract",
        "p11-kit", "gnupg", "pinentry", "gpgme", "keychain", "pass", "samba", "nfs-utils",
        "cifs-utils", "sshfs", "davfs2", "fuse2", "fuse3", "parted", "e2fsprogs", "dosfstools",
        "ntfs-3g", "fdisk", "gdisk", "hdparm", "smartmontools", "lm-sensors"
    )));

    private StudioUserPackagePlugin() {}

    public static Set<String> getAllDefaultPackages() {
        Set<String> all = new HashSet<>();
        all.addAll(DEFAULT_CORE_PACKAGES);
        all.addAll(DEFAULT_DEV_PACKAGES);
        all.addAll(DEFAULT_CLI_PACKAGES);
        all.addAll(DEFAULT_TOR_PRIVACY_PACKAGES);
        all.addAll(DEFAULT_ANDROID_PROOT_PACKAGES);
        all.addAll(DEFAULT_GUI_PACKAGES);
        all.addAll(DEFAULT_EXTRA_UTILITIES_PACKAGES);
        return all;
    }

    public static File getUserChecklistFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_user_checklist.json");
    }

    public static File getRepoChecklistFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_repo_checklist.json");
    }

    public static synchronized JSONObject loadUserChecklist() {
        File file = getUserChecklistFile();
        if (file.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                return new JSONObject(sb.toString());
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed reading user checklist JSON: " + t.getMessage());
            }
        }
        JSONObject json = new JSONObject();
        try {
            json.put("user_packages", new JSONArray());
            json.put("github_fetched_tools", new JSONArray());
        } catch (Throwable ignored) {}
        return json;
    }

    public static synchronized void saveUserChecklist(JSONObject json) {
        File file = getUserChecklistFile();
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed writing user checklist JSON: " + t.getMessage());
        }
    }

    public static synchronized JSONObject loadRepoChecklist() {
        File file = getRepoChecklistFile();
        if (file.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                return new JSONObject(sb.toString());
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed reading repo checklist JSON: " + t.getMessage());
            }
        }
        JSONObject json = new JSONObject();
        try {
            JSONArray repos = new JSONArray();
            repos.put("termux-main");
            repos.put("root-repo");
            repos.put("x11-repo");
            repos.put("tur-repo");
            repos.put("glibc-repo");
            repos.put("tur-pypi-wheels");
            json.put("enabled_repositories", repos);
        } catch (Throwable ignored) {}
        return json;
    }

    public static synchronized void saveRepoChecklist(JSONObject json) {
        File file = getRepoChecklistFile();
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed writing repo checklist JSON: " + t.getMessage());
        }
    }

    public static synchronized boolean addUserPackage(@NonNull String pkg) {
        String clean = pkg.trim().toLowerCase(java.util.Locale.ROOT);
        if (!PKG_NAME_PATTERN.matcher(clean).matches()) return false;
        try {
            JSONObject json = loadUserChecklist();
            JSONArray array = json.optJSONArray("user_packages");
            if (array == null) array = new JSONArray();
            Set<String> set = new HashSet<>();
            for (int i = 0; i < array.length(); i++) set.add(array.getString(i));
            if (set.add(clean)) {
                JSONArray newArray = new JSONArray();
                for (String s : set) newArray.put(s);
                json.put("user_packages", newArray);
                saveUserChecklist(json);
                return true;
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error adding user package " + pkg + ": " + t.getMessage());
        }
        return false;
    }

    public static synchronized boolean removeUserPackage(@NonNull String pkg) {
        String clean = pkg.trim().toLowerCase(java.util.Locale.ROOT);
        try {
            JSONObject json = loadUserChecklist();
            JSONArray array = json.optJSONArray("user_packages");
            if (array != null) {
                JSONArray newArray = new JSONArray();
                boolean removed = false;
                for (int i = 0; i < array.length(); i++) {
                    String item = array.getString(i);
                    if (clean.equals(item)) removed = true;
                    else newArray.put(item);
                }
                if (removed) {
                    json.put("user_packages", newArray);
                    saveUserChecklist(json);
                    return true;
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error removing user package " + pkg + ": " + t.getMessage());
        }
        return false;
    }

    public static synchronized Set<String> getMergedChecklist() {
        Set<String> set = new HashSet<>(getAllDefaultPackages());
        try {
            JSONObject json = loadUserChecklist();
            JSONArray array = json.optJSONArray("user_packages");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    String p = array.getString(i);
                    if (PKG_NAME_PATTERN.matcher(p).matches()) set.add(p);
                }
            }
        } catch (Throwable ignored) {}
        return set;
    }

    public static synchronized void harvestUserInstalledPackages() {
        try {
            File dpkgBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg-query");
            if (!dpkgBin.exists()) return;

            ProcessBuilder pb = new ProcessBuilder(dpkgBin.getAbsolutePath(), "-W", "-f=${Package}\n");
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            Set<String> installed = new HashSet<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String name = line.trim().toLowerCase(java.util.Locale.ROOT);
                    if (!name.isEmpty() && PKG_NAME_PATTERN.matcher(name).matches()) {
                        installed.add(name);
                    }
                }
            }
            proc.waitFor();

            Set<String> defaults = getAllDefaultPackages();
            JSONObject json = loadUserChecklist();
            JSONArray array = json.optJSONArray("user_packages");
            Set<String> userTracked = new HashSet<>();
            if (array != null) {
                for (int i = 0; i < array.length(); i++) userTracked.add(array.getString(i));
            }

            boolean changed = false;
            for (String pkg : installed) {
                if (defaults.contains(pkg)) continue;
                if (pkg.startsWith("lib") || pkg.endsWith("-dev") || pkg.endsWith("-static")) continue;
                if (userTracked.add(pkg)) {
                    changed = true;
                }
            }

            if (changed) {
                JSONArray newArray = new JSONArray();
                for (String s : userTracked) newArray.put(s);
                json.put("user_packages", newArray);
                saveUserChecklist(json);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Harvesting user installed packages failed: " + t.getMessage());
        }
    }

    public static void ensureChecklistCliScript(@NonNull Context context) {
        try {
            File dpkgBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg");
            if (!dpkgBin.exists()) return;
            File binDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin");
            if (!binDir.isDirectory()) return;

            File cliScript = new File(binDir, "studio-checklist");
            String content = "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
                "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\"\n" +
                "export HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"\n" +
                "export PATH=\"$PREFIX/bin:$PATH\"\n" +
                "JSON_FILE=\"$HOME/.studio_user_checklist.json\"\n" +
                "\n" +
                "case \"$1\" in\n" +
                "  list)\n" +
                "    echo \"[Studio Checklist] Tracked User Packages:\"\n" +
                "    if [ -f \"$JSON_FILE\" ] && command -v jq >/dev/null 2>&1; then\n" +
                "      jq -r '.user_packages[]' \"$JSON_FILE\" 2>/dev/null || cat \"$JSON_FILE\"\n" +
                "    elif [ -f \"$JSON_FILE\" ]; then\n" +
                "      cat \"$JSON_FILE\"\n" +
                "    else\n" +
                "      echo \"(None)\"\n" +
                "    fi\n" +
                "    ;;\n" +
                "  add)\n" +
                "    shift\n" +
                "    for p in \"$@\"; do\n" +
                "      echo \"Adding '$p' to checklist...\"\n" +
                "      am broadcast -a com.termux.action.ADD_CHECKLIST_PKG --es pkg \"$p\" -n " + TermuxConstants.TERMUX_PACKAGE_NAME + "/.app.event.SystemEventReceiver >/dev/null 2>&1 || true\n" +
                "    done\n" +
                "    ;;\n" +
                "  remove)\n" +
                "    shift\n" +
                "    for p in \"$@\"; do\n" +
                "      echo \"Removing '$p' from checklist...\"\n" +
                "      am broadcast -a com.termux.action.REMOVE_CHECKLIST_PKG --es pkg \"$p\" -n " + TermuxConstants.TERMUX_PACKAGE_NAME + "/.app.event.SystemEventReceiver >/dev/null 2>&1 || true\n" +
                "    done\n" +
                "    ;;\n" +
                "  repos)\n" +
                "    echo \"[Studio Checklist] Enabled Repositories:\"\n" +
                "    cat \"$HOME/.studio_repo_checklist.json\" 2>/dev/null || echo \"termux-main-cf, root-repo, x11-repo, tur-repo, tor-privacy-stack, tur-pypi-wheels\"\n" +
                "    ;;\n" +
                "  harvest)\n" +
                "    echo \"[Studio Checklist] Harvesting user-installed packages...\"\n" +
                "    am broadcast -a com.termux.action.HARVEST_CHECKLIST_PKGS -n " + TermuxConstants.TERMUX_PACKAGE_NAME + "/.app.event.SystemEventReceiver >/dev/null 2>&1 || true\n" +
                "    ;;\n" +
                "  *)\n" +
                "    echo \"Usage: studio-checklist [list|add <pkg...>|remove <pkg>|repos|harvest]\"\n" +
                "    ;;\n" +
                "esac\n";

            content = content.replace("\r\n", "\n").replace("\r", "\n");
            try (FileOutputStream fos = new FileOutputStream(cliScript, false)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            try {
                android.system.Os.chmod(cliScript.getAbsolutePath(), 0700);
            } catch (Throwable ignored) {
                //noinspection ResultOfMethodCallIgnored
                cliScript.setReadable(true, true);
                //noinspection ResultOfMethodCallIgnored
                cliScript.setExecutable(true, true);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed writing studio-checklist CLI script: " + t.getMessage());
        }
    }

    public static void showChecklistManagerDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        activity.runOnUiThread(() -> {
            harvestUserInstalledPackages();

            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(48, 36, 48, 36);

            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF161B22);
            bg.setCornerRadius(16f * activity.getResources().getDisplayMetrics().density);
            bg.setStroke((int) (1.5f * activity.getResources().getDisplayMetrics().density), palette.primary);
            root.setBackground(bg);

            TextView title = new TextView(activity);
            title.setText("Manage Environment Sync Checklist");
            title.setTextSize(18);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            title.setTextColor(palette.primary);
            root.addView(title);

            TextView subtitle = new TextView(activity);
            subtitle.setText("Tracked packages are audited every hour and restored automatically if missing.");
            subtitle.setTextSize(12);
            subtitle.setTextColor(0xFF8B949E);
            subtitle.setPadding(0, 8, 0, 24);
            root.addView(subtitle);

            EditText addInput = new EditText(activity);
            addInput.setHint("Add package name (e.g. ffmpeg, ripgrep)");
            addInput.setInputType(InputType.TYPE_CLASS_TEXT);
            addInput.setHintTextColor(0xFF8B949E);
            addInput.setTextColor(0xFFECEFF1);
            root.addView(addInput);

            TextView currentList = new TextView(activity);
            currentList.setTypeface(android.graphics.Typeface.MONOSPACE);
            currentList.setTextSize(12);
            currentList.setTextColor(0xFFC9D1D9);
            currentList.setPadding(0, 16, 0, 16);

            Set<String> merged = getMergedChecklist();
            JSONObject userJson = loadUserChecklist();
            JSONArray userPkgs = userJson.optJSONArray("user_packages");
            List<String> userList = new ArrayList<>();
            if (userPkgs != null) {
                for (int i = 0; i < userPkgs.length(); i++) userList.add(userPkgs.optString(i));
            }

            StringBuilder sb = new StringBuilder();
            sb.append("Total Checklist Packages: ").append(merged.size()).append("\n");
            sb.append("Default Master Stack: ").append(getAllDefaultPackages().size()).append(" pkgs\n");
            sb.append("User-Added / Harvested (").append(userList.size()).append("):\n");
            if (userList.isEmpty()) {
                sb.append("  (None added yet)\n");
            } else {
                for (String u : userList) sb.append("  + ").append(u).append("\n");
            }
            currentList.setText(sb.toString());

            ScrollView scroll = new ScrollView(activity);
            scroll.addView(currentList);
            scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (220 * activity.getResources().getDisplayMetrics().density)
            ));
            root.addView(scroll);

            MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
            builder.setView(root)
                .setPositiveButton("Add Package", (dialog, which) -> {
                    String input = addInput.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
                    if (!input.isEmpty()) {
                        if (addUserPackage(input)) {
                            Toast.makeText(activity, "Added '" + input + "' to checklist!", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(activity, "Invalid package name: " + input, Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNeutralButton("Run Full Sync Now", (dialog, which) -> {
                    Toast.makeText(activity, "Scanning Termux directory & fortifying environment...", Toast.LENGTH_SHORT).show();
                    StudioMassSyncEngine.runFullAuditAndSync(activity, true);
                })
                .setNegativeButton("Close", null);

            StudioDialogHelper.showThemedDialog(builder);
        });
    }
}
