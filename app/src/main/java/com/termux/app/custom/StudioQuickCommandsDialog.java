package com.termux.app.custom;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ShizukuXtra-style Quick Commands reference popup summoned from the side drawer {@code i} button
 * next to Settings. Lets users search, browse recently used commands, insert into the active prompt,
 * execute directly, copy built-in Termux Studio CLI commands, or jump into AI App Health Monitor.
 */
public final class StudioQuickCommandsDialog {

    private static final String PREF_RECENT_COMMANDS = "studio_quick_commands_recent";
    private static final int MAX_RECENT = 4;

    public static final class CommandItem {
        @NonNull public final String category;
        @NonNull public final String command;
        @NonNull public final String description;
        public final boolean hasPlaceholder;

        public CommandItem(@NonNull String category, @NonNull String command, @NonNull String description) {
            this.category = category;
            this.command = command;
            this.description = description;
            this.hasPlaceholder = command.contains("<") && command.contains(">");
        }
    }

    private static final List<CommandItem> CATALOG;

    static {
        List<CommandItem> list = new ArrayList<>();

        // Core & Packages
        list.add(new CommandItem("Core & Packages", "pkg update && pkg upgrade -y", "Update APT repositories and upgrade installed packages"));
        list.add(new CommandItem("Core & Packages", "termux-change-repo", "Open Termux Studio APT mirror selector"));
        list.add(new CommandItem("Core & Packages", "studio-checklist", "Manage your tracked package checklist for Toolkit Sync"));
        list.add(new CommandItem("Core & Packages", "studio-install-basics", "Install Beginner's Toolbox starter CLI suite"));
        list.add(new CommandItem("Core & Packages", "termux-setup-storage", "Link Android shared storage folders to ~/storage"));

        // Privileges & Bridges
        list.add(new CommandItem("Privileges & Bridges", "rish", "Open interactive Shizuku shell (embedded native rish)"));
        list.add(new CommandItem("Privileges & Bridges", "rish -c \"id\"", "Run a single privileged command through Shizuku"));
        list.add(new CommandItem("Privileges & Bridges", "adb-su", "Open interactive Wireless ADB shell session"));
        list.add(new CommandItem("Privileges & Bridges", "sudo <cmd>", "Run command via best available bridge (Root / Shizuku / ADB)"));
        list.add(new CommandItem("Privileges & Bridges", "tsu", "Switch to interactive root shell (Magisk / KernelSU / APatch)"));

        // Linux Environments
        list.add(new CommandItem("Linux Environments", "studio-distro-boot debian", "Launch or install Debian PRoot Linux environment"));
        list.add(new CommandItem("Linux Environments", "studio-distro-boot ubuntu", "Launch or install Ubuntu PRoot Linux environment"));
        list.add(new CommandItem("Linux Environments", "studio-distro-boot alpine", "Launch or install Alpine PRoot Linux environment"));
        list.add(new CommandItem("Linux Environments", "proot-distro list", "List all available and installed PRoot Linux distros"));

        // Desktop X11 & GUI
        list.add(new CommandItem("Desktop X11 & GUI", "start-gui", "Start built-in Termux:X11 display and XFCE4 desktop"));
        list.add(new CommandItem("Desktop X11 & GUI", "stop-gui", "Stop active Termux:X11 server and desktop session"));
        list.add(new CommandItem("Desktop X11 & GUI", "termux-x11 :0", "Start embedded Lorie X11 display server manually"));

        // Secret Vault & Security
        list.add(new CommandItem("Secret Vault & Security", "nano -v <file>", "Edit or create a Secret Vault encrypted file (-v flag)"));
        list.add(new CommandItem("Secret Vault & Security", "studio-vault-cli list", "List entries stored in hardware AES-256-GCM Secret Vault"));
        list.add(new CommandItem("Secret Vault & Security", "studio-vault-cli status", "Check Secret Vault lock and bridge status"));

        // Tunnels, Clipboard & SAF
        list.add(new CommandItem("Tunnels, Clipboard & SAF", "studio-tunnel list", "List active native SSH / TCP port-forwarding tunnels"));
        list.add(new CommandItem("Tunnels, Clipboard & SAF", "studio-clip get", "Read current Android clipboard or clip history"));
        list.add(new CommandItem("Tunnels, Clipboard & SAF", "studio-clip set \"text\"", "Write text directly to the Android clipboard"));
        list.add(new CommandItem("Tunnels, Clipboard & SAF", "saf-bridge ls", "Browse Android SAF-granted folders from the terminal"));

        // Termux:API (Built-in)
        list.add(new CommandItem("Termux:API (Built-in)", "termux-battery-status", "Print live device battery, voltage & temperature JSON"));
        list.add(new CommandItem("Termux:API (Built-in)", "termux-wifi-connectioninfo", "Inspect active Wi-Fi SSID, IP & link speed"));
        list.add(new CommandItem("Termux:API (Built-in)", "termux-toast \"Hello\"", "Show a native Android toast notification"));
        list.add(new CommandItem("Termux:API (Built-in)", "termux-notification -t \"Done\" -c \"Build ok\"", "Post an Android notification from the shell"));

        // Reset & Recovery
        list.add(new CommandItem("Reset & Recovery", "renew session", "Reset the active terminal session cleanly"));
        list.add(new CommandItem("Reset & Recovery", "renew settings", "Restore Termux Studio preferences to defaults"));
        list.add(new CommandItem("Reset & Recovery", "renew termux", "Soft reset Termux environment (keeps ~/ home files)"));
        list.add(new CommandItem("Reset & Recovery", "dpkg --configure -a && apt --fix-broken install -y", "Repair interrupted APT/dpkg package state safely"));

        CATALOG = Collections.unmodifiableList(list);
    }

    private StudioQuickCommandsDialog() {}

    @NonNull
    public static List<CommandItem> getCatalog() {
        return CATALOG;
    }

    @NonNull
    public static List<CommandItem> filterCatalog(@Nullable String query) {
        if (query == null || query.trim().isEmpty()) {
            return CATALOG;
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<CommandItem> filtered = new ArrayList<>();
        for (CommandItem item : CATALOG) {
            if (item.command.toLowerCase(Locale.ROOT).contains(needle)
                || item.description.toLowerCase(Locale.ROOT).contains(needle)
                || item.category.toLowerCase(Locale.ROOT).contains(needle)) {
                filtered.add(item);
            }
        }
        return filtered;
    }

    public static void show(@NonNull TermuxActivity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        final int padH = StudioThemeEngine.dpToPx(activity, 18);
        final int padV = StudioThemeEngine.dpToPx(activity, 14);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padH, padV, padH, StudioThemeEngine.dpToPx(activity, 6));

        // Header row
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(activity);
        badge.setText("i");
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        badge.setTextColor(0xFF0E1116);
        badge.setGravity(Gravity.CENTER);
        int badgeSize = StudioThemeEngine.dpToPx(activity, 24);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(badgeSize, badgeSize);
        badgeLp.setMarginEnd(StudioThemeEngine.dpToPx(activity, 10));
        badge.setLayoutParams(badgeLp);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setShape(GradientDrawable.OVAL);
        badgeBg.setColor(palette.primary);
        badge.setBackground(badgeBg);
        headerRow.addView(badge);

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(activity);
        title.setText("Quick Commands");
        title.setTextColor(0xFFF0F6FC);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        TextView subtitle = new TextView(activity);
        subtitle.setText("Tap a command to insert into terminal, or Run / Copy");
        subtitle.setTextColor(0xFF9AA7B5);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        titleCol.addView(subtitle);
        headerRow.addView(titleCol);

        root.addView(headerRow);

        // Search input
        EditText searchInput = new EditText(activity);
        searchInput.setHint("Filter commands (e.g. rish, x11, vault, pkg)...");
        searchInput.setHintTextColor(0xFF7D8A99);
        searchInput.setTextColor(0xFFECEFF1);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        searchInput.setSingleLine(true);
        int spH = StudioThemeEngine.dpToPx(activity, 12);
        int spV = StudioThemeEngine.dpToPx(activity, 9);
        searchInput.setPadding(spH, spV, spH, spV);
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setShape(GradientDrawable.RECTANGLE);
        searchBg.setColor(0xFF232830);
        searchBg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 14));
        searchBg.setStroke(StudioThemeEngine.dpToPx(activity, 1f), (palette.primary & 0x00FFFFFF) | 0x44000000);
        searchInput.setBackground(searchBg);
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = StudioThemeEngine.dpToPx(activity, 12);
        searchLp.bottomMargin = StudioThemeEngine.dpToPx(activity, 10);
        searchInput.setLayoutParams(searchLp);
        root.addView(searchInput);

        // Scrollable categorized list
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        int maxListHeight = Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.56f);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight);
        scroll.setLayoutParams(scrollLp);

        LinearLayout listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll);

        final AlertDialog[] dialogRef = new AlertDialog[1];

        TextView healthChip = createActionPill(activity, "Health Audit", 0xFF252D38, palette.primaryLight, v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            StudioAiHealthMonitor.showHealthMonitorDialog(activity);
        });
        headerRow.addView(healthChip);

        Runnable rebuild = () -> {
            String query = searchInput.getText() == null ? "" : searchInput.getText().toString();
            List<CommandItem> filtered = filterCatalog(query);
            List<CommandItem> display = query.trim().isEmpty()
                ? prependRecentCommands(activity, filtered)
                : filtered;
            populateCommands(activity, listContainer, display, palette, dialogRef);
        };
        rebuild.run();

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { rebuild.run(); }
        });

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity)
            .setView(root)
            .setNegativeButton("Close", null);

        AlertDialog dialog = StudioDialogHelper.showThemedDialog(activity, builder);
        dialogRef[0] = dialog;
    }

    @NonNull
    private static List<CommandItem> prependRecentCommands(@NonNull Context context,
                                                           @NonNull List<CommandItem> base) {
        String raw = StudioPrefsManager.getSharedPreferences(context).getString(PREF_RECENT_COMMANDS, "");
        if (raw.trim().isEmpty()) return base;
        String[] recentCmds = raw.split("\n");
        List<CommandItem> out = new ArrayList<>(base.size() + MAX_RECENT);
        for (String rc : recentCmds) {
            String cmd = rc.trim();
            if (cmd.isEmpty()) continue;
            for (CommandItem item : base) {
                if (item.command.equals(cmd)) {
                    out.add(new CommandItem("Recently Used", item.command, item.description));
                    break;
                }
            }
        }
        out.addAll(base);
        return out;
    }

    private static void recordRecentCommand(@NonNull Context context, @NonNull String command) {
        try {
            String raw = StudioPrefsManager.getSharedPreferences(context).getString(PREF_RECENT_COMMANDS, "");
            List<String> list = new ArrayList<>();
            list.add(command);
            if (!raw.isEmpty()) {
                for (String line : raw.split("\n")) {
                    String t = line.trim();
                    if (!t.isEmpty() && !t.equals(command) && list.size() < MAX_RECENT) {
                        list.add(t);
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append('\n');
                sb.append(list.get(i));
            }
            StudioPrefsManager.getSharedPreferences(context).edit()
                .putString(PREF_RECENT_COMMANDS, sb.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private static void populateCommands(
        @NonNull TermuxActivity activity,
        @NonNull LinearLayout container,
        @NonNull List<CommandItem> items,
        @NonNull StudioThemeEngine.Palette palette,
        @NonNull AlertDialog[] dialogRef
    ) {
        container.removeAllViews();
        if (items.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No matching commands found.");
            empty.setTextColor(0xFF9AA7B5);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, StudioThemeEngine.dpToPx(activity, 24), 0, StudioThemeEngine.dpToPx(activity, 24));
            container.addView(empty);
            return;
        }

        Map<String, List<CommandItem>> grouped = new LinkedHashMap<>();
        for (CommandItem item : items) {
            List<CommandItem> bucket = grouped.get(item.category);
            if (bucket == null) {
                bucket = new ArrayList<>();
                grouped.put(item.category, bucket);
            }
            bucket.add(item);
        }

        boolean firstCat = true;
        for (Map.Entry<String, List<CommandItem>> entry : grouped.entrySet()) {
            TextView catHeader = new TextView(activity);
            catHeader.setText(entry.getKey().toUpperCase(Locale.ROOT));
            catHeader.setTextColor(palette.primaryLight);
            catHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            catHeader.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams catLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            catLp.topMargin = StudioThemeEngine.dpToPx(activity, firstCat ? 2 : 12);
            catLp.bottomMargin = StudioThemeEngine.dpToPx(activity, 6);
            catHeader.setLayoutParams(catLp);
            container.addView(catHeader);
            firstCat = false;

            for (CommandItem item : entry.getValue()) {
                container.addView(buildCommandCard(activity, item, palette, dialogRef));
            }
        }
        StudioFontHelper.applyGlobalFont(activity, container);
    }

    @NonNull
    private static View buildCommandCard(
        @NonNull TermuxActivity activity,
        @NonNull CommandItem item,
        @NonNull StudioThemeEngine.Palette palette,
        @NonNull AlertDialog[] dialogRef
    ) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int padH = StudioThemeEngine.dpToPx(activity, 12);
        int padV = StudioThemeEngine.dpToPx(activity, 9);
        card.setPadding(padH, padV, padH, padV);

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setShape(GradientDrawable.RECTANGLE);
        cardBg.setColor(0xFF232830);
        cardBg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 14));
        cardBg.setStroke(StudioThemeEngine.dpToPx(activity, 1f), 0x1FFFFFFF);
        card.setBackground(cardBg);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = StudioThemeEngine.dpToPx(activity, 7);
        card.setLayoutParams(cardLp);

        TextView cmdTv = new TextView(activity);
        cmdTv.setText(item.command);
        cmdTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        cmdTv.setTextColor(0xFFF0F6FC);
        cmdTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        card.addView(cmdTv);

        TextView descTv = new TextView(activity);
        descTv.setText(item.description);
        descTv.setTextColor(0xFFA7B3C0);
        descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = StudioThemeEngine.dpToPx(activity, 2);
        descTv.setLayoutParams(descLp);
        card.addView(descTv);

        // Action chips row
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = StudioThemeEngine.dpToPx(activity, 7);
        actions.setLayoutParams(actLp);

        actions.addView(createActionPill(activity, "Copy", 0xFF2D333C, 0xFFD0D7DE,
            v -> copyToClipboard(activity, item.command)));

        actions.addView(createActionPill(activity, "Insert", 0xFF2D333C, palette.primaryLight, v -> {
            sendCommandToTerminal(activity, item.command, false);
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        }));

        if (!item.hasPlaceholder) {
            actions.addView(createActionPill(activity, "Run", palette.primary, 0xFF0E1116, v -> {
                sendCommandToTerminal(activity, item.command, true);
                if (dialogRef[0] != null) dialogRef[0].dismiss();
            }));
        }

        card.addView(actions);

        // Tapping the card itself inserts the command cleanly into the prompt
        card.setOnClickListener(v -> {
            sendCommandToTerminal(activity, item.command, false);
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        });

        return card;
    }

    @NonNull
    private static TextView createActionPill(
        @NonNull Context context,
        @NonNull String label,
        int bgColor,
        int textColor,
        @NonNull View.OnClickListener listener
    ) {
        TextView pill = new TextView(context);
        pill.setText(label);
        pill.setTextColor(textColor);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        pill.setTypeface(Typeface.DEFAULT_BOLD);
        int h = StudioThemeEngine.dpToPx(context, 10);
        int v = StudioThemeEngine.dpToPx(context, 4);
        pill.setPadding(h, v, h, v);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(bgColor);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(context, 10));
        pill.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(StudioThemeEngine.dpToPx(context, 6));
        pill.setLayoutParams(lp);
        pill.setOnClickListener(listener);
        return pill;
    }

    private static void sendCommandToTerminal(
        @NonNull TermuxActivity activity,
        @NonNull String command,
        boolean execute
    ) {
        recordRecentCommand(activity, command);
        TerminalSession session = activity.getCurrentSession();
        if (session == null || !session.isRunning()) {
            copyToClipboard(activity, command);
            Toast.makeText(activity, "No active session — copied command instead", Toast.LENGTH_SHORT).show();
            return;
        }
        session.write(execute ? (command + "\n") : command);
        if (!execute) {
            Toast.makeText(activity, "Inserted: " + command, Toast.LENGTH_SHORT).show();
        }
    }

    private static void copyToClipboard(@NonNull Context context, @NonNull String command) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Termux Quick Command", command));
                Toast.makeText(context, "Copied: " + command, Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }
}
