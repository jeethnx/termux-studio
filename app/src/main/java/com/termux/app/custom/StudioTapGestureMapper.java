package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.app.TermuxActivity;
import com.termux.app.activities.SettingsActivity;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * User-friendly Double-Tap &amp; Triple-Tap gesture mapper for the terminal canvas.
 * Lets users bind double-tap or triple-tap to any Termux Studio feature (Hint Mode, Atlas AI
 * Drawer/HUD, Welcome Header, Terminal Menu, Sessions Drawer, Paste, Select URLs, New Session,
 * Error Logs, Proxy Dashboard, Native Secret Safe, Reset, Settings) or to any custom shell
 * command / {@code .sh} script.
 */
public final class StudioTapGestureMapper {

    public static final String ACTION_NONE = "none";
    public static final String ACTION_HINT_MODE = "hint_mode";
    public static final String ACTION_AI_DRAWER = "ai_drawer";
    public static final String ACTION_AI_HUD = "ai_hud";
    public static final String ACTION_WELCOME_HUD = "welcome_hud";
    public static final String ACTION_MORE_MENU = "more_menu";
    public static final String ACTION_SESSIONS_DRAWER = "sessions_drawer";
    public static final String ACTION_PASTE = "paste";
    public static final String ACTION_SELECT_URL = "select_url";
    public static final String ACTION_NEW_SESSION = "new_session";
    public static final String ACTION_ERROR_LOGS = "error_logs";
    public static final String ACTION_PROXY_DASHBOARD = "proxy_dashboard";
    public static final String ACTION_SECRET_SAFE = "secret_safe";
    public static final String ACTION_BYTE_MIXER_CANVAS = "byte_mixer_canvas";
    public static final String ACTION_USB_OTG_SUITE = "usb_otg_suite";
    public static final String ACTION_WIRED_ADB_SUITE = "wired_adb_suite";
    public static final String ACTION_NFC_HARDWARE_SUITE = "nfc_hardware_suite";
    public static final String ACTION_ONE_TAP_ADMIN = "one_tap_admin";
    public static final String ACTION_RESET_TERMINAL = "reset_terminal";
    public static final String ACTION_OPEN_SETTINGS = "open_settings";
    public static final String ACTION_CUSTOM_COMMAND = "custom_command";

    private static final String KEY_DOUBLE_ACTION = "studio_double_tap_action";
    private static final String KEY_DOUBLE_CMD = "studio_double_tap_custom_cmd";
    private static final String KEY_DOUBLE_AUTO_ENTER = "studio_double_tap_custom_auto_enter";

    private static final String KEY_TRIPLE_ACTION = "studio_triple_tap_action";
    private static final String KEY_TRIPLE_CMD = "studio_triple_tap_custom_cmd";
    private static final String KEY_TRIPLE_AUTO_ENTER = "studio_triple_tap_custom_auto_enter";

    public static final class ActionSpec {
        public final String id;
        public final String title;
        public final String subtitle;

        ActionSpec(String id, String title, String subtitle) {
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
        }
    }

    private static final List<ActionSpec> ACTIONS = Collections.unmodifiableList(Arrays.asList(
        new ActionSpec(ACTION_NONE, "Disabled (Off)", "No action triggered on multi-tap"),
        new ActionSpec(ACTION_HINT_MODE, "Hint Mode", "Highlight & navigate URLs, paths, IPs, UUIDs & git hashes"),
        new ActionSpec(ACTION_BYTE_MIXER_CANVAS, "Byte Mixer Canvas", "Open the interactive Byte Mixer Canvas & Sandbox"),
        new ActionSpec(ACTION_USB_OTG_SUITE, "USB & OTG Suite", "Adaptive USB Host/Peripheral telemetry, Serial & SD/USB formatter"),
        new ActionSpec(ACTION_WIRED_ADB_SUITE, "Wired ADB Suite", "Bidirectional wired ADB shell, logcat, tunnels & APK install"),
        new ActionSpec(ACTION_NFC_HARDWARE_SUITE, "NFC & Hardware Suite", "Read, write, clone & automate NFC tags, Torch, Sensors & IR"),
        new ActionSpec(ACTION_ONE_TAP_ADMIN, "Admin Privileges", "Grant Device Admin in one tap or revoke privileges inside app"),
        new ActionSpec(ACTION_AI_DRAWER, "Atlas AI Chat Drawer", "Slide open the right-side AI chat drawer"),
        new ActionSpec(ACTION_AI_HUD, "Atlas AI Transparent HUD", "Drop down the quick transparent AI prompt box"),
        new ActionSpec(ACTION_WELCOME_HUD, "Toggle Welcome Header", "Summon or hide the top status header"),
        new ActionSpec(ACTION_MORE_MENU, "Terminal Actions Menu", "Open the themed More… actions sheet"),
        new ActionSpec(ACTION_SESSIONS_DRAWER, "Sessions Sidebar", "Open or close the left terminal sessions drawer"),
        new ActionSpec(ACTION_PASTE, "Paste Clipboard", "Paste clipboard contents into the active session"),
        new ActionSpec(ACTION_SELECT_URL, "Select URLs", "Pick & open URLs from terminal scrollback"),
        new ActionSpec(ACTION_NEW_SESSION, "New Termux Session", "Launch a fresh Termux terminal session"),
        new ActionSpec(ACTION_ERROR_LOGS, "Error Log Panel", "Toggle the live error log drop-down"),
        new ActionSpec(ACTION_PROXY_DASHBOARD, "Proxy Dashboard", "Open Protective Anonymising Proxy controls"),
        new ActionSpec(ACTION_SECRET_SAFE, "Secret Vault", "Open the full-page hardware AES-256-GCM Secret Vault"),
        new ActionSpec(ACTION_RESET_TERMINAL, "Reset Terminal", "Reset & refresh the active terminal emulator"),
        new ActionSpec(ACTION_OPEN_SETTINGS, "Open Settings", "Jump straight to Termux Studio Settings"),
        new ActionSpec(ACTION_CUSTOM_COMMAND, "Run Custom Script / Command…", "Execute any shell command or .sh script")
    ));

    private StudioTapGestureMapper() {}

    @NonNull
    public static String getAction(@NonNull Context context, int tapCount) {
        SharedPreferences prefs = StudioPrefsManager.getSharedPreferences(context);
        String key = (tapCount == 3) ? KEY_TRIPLE_ACTION : KEY_DOUBLE_ACTION;
        String val = prefs.getString(key, ACTION_NONE);
        return (val == null || val.isEmpty()) ? ACTION_NONE : val;
    }

    public static void setAction(@NonNull Context context, int tapCount, @NonNull String actionId) {
        String key = (tapCount == 3) ? KEY_TRIPLE_ACTION : KEY_DOUBLE_ACTION;
        StudioPrefsManager.getSharedPreferences(context).edit().putString(key, actionId).apply();
    }

    @NonNull
    public static String getCustomCommand(@NonNull Context context, int tapCount) {
        String key = (tapCount == 3) ? KEY_TRIPLE_CMD : KEY_DOUBLE_CMD;
        String val = StudioPrefsManager.getSharedPreferences(context).getString(key, "");
        return val == null ? "" : val;
    }

    public static boolean isCustomAutoEnter(@NonNull Context context, int tapCount) {
        String key = (tapCount == 3) ? KEY_TRIPLE_AUTO_ENTER : KEY_DOUBLE_AUTO_ENTER;
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(key, true);
    }

    public static void setCustomCommand(@NonNull Context context, int tapCount, @NonNull String cmd, boolean autoEnter) {
        String actionKey = (tapCount == 3) ? KEY_TRIPLE_ACTION : KEY_DOUBLE_ACTION;
        String cmdKey = (tapCount == 3) ? KEY_TRIPLE_CMD : KEY_DOUBLE_CMD;
        String enterKey = (tapCount == 3) ? KEY_TRIPLE_AUTO_ENTER : KEY_DOUBLE_AUTO_ENTER;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(actionKey, ACTION_CUSTOM_COMMAND)
            .putString(cmdKey, cmd.trim())
            .putBoolean(enterKey, autoEnter)
            .apply();
    }

    public static boolean isDoubleTapConfigured(@NonNull Context context) {
        return !ACTION_NONE.equals(getAction(context, 2));
    }

    public static boolean isTripleTapConfigured(@NonNull Context context) {
        return !ACTION_NONE.equals(getAction(context, 3));
    }

    public static boolean isAnyMultiTapConfigured(@NonNull Context context) {
        return isDoubleTapConfigured(context) || isTripleTapConfigured(context);
    }

    @NonNull
    public static String getSummary(@NonNull Context context, int tapCount) {
        String id = getAction(context, tapCount);
        if (ACTION_CUSTOM_COMMAND.equals(id)) {
            String cmd = getCustomCommand(context, tapCount);
            if (cmd.isEmpty()) return "Custom Script / Command (not set)";
            String shortCmd = cmd.length() > 36 ? cmd.substring(0, 35) + "…" : cmd;
            return "Run: " + shortCmd + (isCustomAutoEnter(context, tapCount) ? "" : " (no Enter)");
        }
        for (ActionSpec spec : ACTIONS) {
            if (spec.id.equals(id)) return spec.title;
        }
        return "Disabled (Off)";
    }

    /** Executes the mapped action for double-tap ({@code 2}) or triple-tap ({@code 3}). */
    public static boolean execute(@NonNull TermuxActivity activity, int tapCount) {
        String action = getAction(activity, tapCount);
        if (ACTION_NONE.equals(action)) return false;

        TerminalView tv = activity.getTerminalView();
        if (tv != null) {
            tv.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        }

        switch (action) {
            case ACTION_HINT_MODE:
                if (activity.getHintModeController() != null) {
                    activity.getHintModeController().handleCommand("toggle");
                }
                return true;

            case ACTION_AI_DRAWER:
                if (activity.getNativeUpgradeController() != null) {
                    activity.getNativeUpgradeController().toggleAiDrawer();
                }
                return true;

            case ACTION_AI_HUD:
                if (activity.getNativeUpgradeController() != null) {
                    activity.getNativeUpgradeController().openAiHud();
                }
                return true;

            case ACTION_WELCOME_HUD:
                if (activity.getNativeUpgradeController() != null) {
                    activity.getNativeUpgradeController().toggleWelcomeHud();
                }
                return true;

            case ACTION_MORE_MENU:
                activity.showThemedMoreContextMenu();
                return true;

            case ACTION_SESSIONS_DRAWER: {
                DrawerLayout drawer = activity.getDrawer();
                if (drawer != null) {
                    if (drawer.isDrawerOpen(GravityCompat.START)) drawer.closeDrawer(GravityCompat.START);
                    else drawer.openDrawer(GravityCompat.START);
                }
                return true;
            }

            case ACTION_PASTE:
                if (activity.getTermuxTerminalSessionClient() != null) {
                    activity.getTermuxTerminalSessionClient().onPasteTextFromClipboard(activity.getCurrentSession());
                }
                return true;

            case ACTION_SELECT_URL:
                if (activity.getTermuxTerminalViewClient() != null) {
                    activity.getTermuxTerminalViewClient().showUrlSelection();
                }
                return true;

            case ACTION_NEW_SESSION:
                if (activity.getTermuxTerminalSessionClient() != null) {
                    activity.getTermuxTerminalSessionClient().addNewSession(false, "TERMUX");
                }
                return true;

            case ACTION_ERROR_LOGS:
                if (activity.getNativeUpgradeController() != null) {
                    activity.getNativeUpgradeController().toggleErrorLogPanel();
                }
                return true;

            case ACTION_PROXY_DASHBOARD:
                StudioProxyDialog.show(activity);
                return true;

            case ACTION_SECRET_SAFE:
                StudioVaultActivity.launch(activity);
                return true;

            case ACTION_BYTE_MIXER_CANVAS:
                new StudioCodePreviewDialog(activity, StudioCodePreviewDialog.CodeType.CANVAS,
                    "", null, null, "Byte Mixer Canvas").preRenderAndShow(null, null);
                return true;

            case ACTION_USB_OTG_SUITE:
                StudioUsbAdbDialog.showUsbOtg(activity);
                return true;

            case ACTION_WIRED_ADB_SUITE:
                StudioUsbAdbDialog.showAdb(activity);
                return true;

            case ACTION_NFC_HARDWARE_SUITE:
                StudioHardwareSuiteDialog.show(activity);
                return true;

            case ACTION_ONE_TAP_ADMIN:
                StudioAdminPrivilegeController.onBlankAdminButtonClicked(activity,
                    activity.getNativeUpgradeController() != null
                        ? activity.getNativeUpgradeController()::refreshStatusIcons : null);
                return true;

            case ACTION_RESET_TERMINAL: {
                TerminalSession session = activity.getCurrentSession();
                if (session != null) {
                    session.reset();
                    activity.showToast(activity.getString(com.termux.R.string.msg_terminal_reset), true);
                    if (activity.getTermuxTerminalSessionClient() != null) {
                        activity.getTermuxTerminalSessionClient().onResetTerminalSession();
                    }
                }
                return true;
            }

            case ACTION_OPEN_SETTINGS:
                activity.startActivity(new Intent(activity, SettingsActivity.class));
                return true;

            case ACTION_CUSTOM_COMMAND: {
                String cmd = getCustomCommand(activity, tapCount);
                if (cmd.isEmpty()) {
                    Toast.makeText(activity, "No custom command configured for " + (tapCount == 3 ? "triple-tap" : "double-tap"), Toast.LENGTH_SHORT).show();
                    return true;
                }
                TerminalSession session = activity.getCurrentSession();
                if (session != null && session.isRunning()) {
                    boolean autoEnter = isCustomAutoEnter(activity, tapCount);
                    session.write(autoEnter ? (cmd + "\n") : cmd);
                    Toast.makeText(activity, (autoEnter ? "Running: " : "Inserted: ") + cmd, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(activity, "No active terminal session", Toast.LENGTH_SHORT).show();
                }
                return true;
            }

            default:
                return false;
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* User-Friendly Material 3 Charcoal Picker Dialog                                      */
    /* ------------------------------------------------------------------------------------ */

    public static void showPickerDialog(@NonNull Activity activity, int tapCount, @Nullable Runnable onUpdated) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        final float d = activity.getResources().getDisplayMetrics().density;
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        final String currentId = getAction(activity, tapCount);
        final String gestureLabel = (tapCount == 3) ? "Triple-Tap Action" : "Double-Tap Action";

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (18 * d), (int) (16 * d), (int) (18 * d), (int) (14 * d));
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(0xFF1B1E23);
        rootBg.setCornerRadius(28f * d);
        rootBg.setStroke((int) (1.25f * d), (palette.primary & 0x00FFFFFF) | 0x66000000);
        root.setBackground(rootBg);

        TextView titleTv = new TextView(activity);
        titleTv.setText(gestureLabel);
        titleTv.setTextColor(palette.primary);
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleTv);

        TextView subtitleTv = new TextView(activity);
        subtitleTv.setText("Current: " + getSummary(activity, tapCount)
            + "\nTap any action below to bind it to " + (tapCount == 3 ? "3 quick taps" : "2 quick taps") + " on the terminal.");
        subtitleTv.setTextColor(0xFF9AA4B2);
        subtitleTv.setTextSize(12f);
        subtitleTv.setPadding(0, (int) (4 * d), 0, (int) (12 * d));
        root.addView(subtitleTv);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) (420 * d)));

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
            .setView(root)
            .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        for (ActionSpec spec : ACTIONS) {
            boolean selected = spec.id.equals(currentId);
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding((int) (14 * d), (int) (11 * d), (int) (14 * d), (int) (11 * d));

            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setCornerRadius(14f * d);
            if (selected) {
                cardBg.setColor(palette.container);
                cardBg.setStroke((int) (1.5f * d), palette.primary);
            } else {
                cardBg.setColor(0xFF1D232A);
                cardBg.setStroke((int) (1f * d), 0xFF2B323B);
            }
            card.setBackground(cardBg);

            LinearLayout textCol = new LinearLayout(activity);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView nameTv = new TextView(activity);
            nameTv.setText(spec.title);
            nameTv.setTextColor(selected ? palette.onContainer : 0xFFECEFF1);
            nameTv.setTextSize(14f);
            nameTv.setTypeface(Typeface.DEFAULT_BOLD);
            textCol.addView(nameTv);

            TextView descTv = new TextView(activity);
            String desc = spec.subtitle;
            if (ACTION_CUSTOM_COMMAND.equals(spec.id) && selected) {
                String existingCmd = getCustomCommand(activity, tapCount);
                if (!existingCmd.isEmpty()) desc = "Bound: " + existingCmd;
            }
            descTv.setText(desc);
            descTv.setTextColor(selected ? palette.primaryLight : 0xFF8E99A8);
            descTv.setTextSize(11.5f);
            descTv.setPadding(0, (int) (2 * d), 0, 0);
            textCol.addView(descTv);

            card.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView badge = new TextView(activity);
            badge.setText(selected ? "✓" : (ACTION_CUSTOM_COMMAND.equals(spec.id) ? "›" : ""));
            badge.setTextColor(palette.primary);
            badge.setTextSize(16f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding((int) (10 * d), 0, 0, 0);
            card.addView(badge);

            card.setOnClickListener(v -> {
                dialog.dismiss();
                if (ACTION_CUSTOM_COMMAND.equals(spec.id)) {
                    showCustomCommandDialog(activity, tapCount, onUpdated);
                } else {
                    setAction(activity, tapCount, spec.id);
                    Toast.makeText(activity, gestureLabel + " → " + spec.title, Toast.LENGTH_SHORT).show();
                    if (onUpdated != null) onUpdated.run();
                }
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (7 * d);
            list.addView(card, lp);
        }

        Button closeBtn = new Button(activity);
        closeBtn.setText("Close");
        closeBtn.setAllCaps(false);
        closeBtn.setTextColor(0xFFECEFF1);
        closeBtn.setTextSize(13f);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(0xFF2B313B);
        closeBg.setCornerRadius(999f * d);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) (40 * d));
        closeLp.topMargin = (int) (8 * d);
        root.addView(closeBtn, closeLp);

        StudioFontHelper.applyGlobalFont(activity, root);
        dialog.show();
    }

    private static void showCustomCommandDialog(@NonNull Activity activity, int tapCount, @Nullable Runnable onUpdated) {
        final float d = activity.getResources().getDisplayMetrics().density;
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        final String gestureLabel = (tapCount == 3) ? "Triple-Tap" : "Double-Tap";

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (18 * d), (int) (16 * d), (int) (18 * d), (int) (14 * d));
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(0xFF1B1E23);
        rootBg.setCornerRadius(28f * d);
        rootBg.setStroke((int) (1.25f * d), (palette.primary & 0x00FFFFFF) | 0x66000000);
        root.setBackground(rootBg);

        TextView titleTv = new TextView(activity);
        titleTv.setText(gestureLabel + " Custom Script / Command");
        titleTv.setTextColor(palette.primary);
        titleTv.setTextSize(17f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleTv);

        TextView hintTv = new TextView(activity);
        hintTv.setText("Enter any shell command or pick a script discovered in your home / shortcuts folders:");
        hintTv.setTextColor(0xFF9AA4B2);
        hintTv.setTextSize(12f);
        hintTv.setPadding(0, (int) (4 * d), 0, (int) (10 * d));
        root.addView(hintTv);

        EditText etCmd = new EditText(activity);
        etCmd.setHint("e.g. bash ~/backup.sh   or   clear && neofetch");
        etCmd.setText(getCustomCommand(activity, tapCount));
        etCmd.setTextColor(0xFFECEFF1);
        etCmd.setHintTextColor(0xFF7B8794);
        etCmd.setTypeface(Typeface.MONOSPACE);
        etCmd.setTextSize(13f);
        etCmd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCmd.setMinLines(2);
        etCmd.setMaxLines(4);
        etCmd.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
        GradientDrawable inBg = new GradientDrawable();
        inBg.setColor(0xFF121417);
        inBg.setCornerRadius(12f * d);
        inBg.setStroke((int) (1.25f * d), palette.primary);
        etCmd.setBackground(inBg);
        root.addView(etCmd);

        // Quick-pick chips for discovered .sh scripts in ~, ~/.shortcuts, ~/.termux, ~/bin
        List<File> scripts = discoverLocalScripts();
        if (!scripts.isEmpty()) {
            TextView scriptsHdr = new TextView(activity);
            scriptsHdr.setText("DETECTED SCRIPTS (TAP TO FILL)");
            scriptsHdr.setTextColor(palette.primaryLight);
            scriptsHdr.setTextSize(10.5f);
            scriptsHdr.setTypeface(Typeface.DEFAULT_BOLD);
            scriptsHdr.setPadding(0, (int) (10 * d), 0, (int) (5 * d));
            root.addView(scriptsHdr);

            HorizontalScrollView hsv = new HorizontalScrollView(activity);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout chipRow = new LinearLayout(activity);
            chipRow.setOrientation(LinearLayout.HORIZONTAL);
            for (File s : scripts) {
                TextView chip = new TextView(activity);
                chip.setText(s.getName());
                chip.setTextColor(0xFFECEFF1);
                chip.setTextSize(12f);
                chip.setTypeface(Typeface.MONOSPACE);
                chip.setPadding((int) (10 * d), (int) (6 * d), (int) (10 * d), (int) (6 * d));
                GradientDrawable cbg = new GradientDrawable();
                cbg.setColor(0xFF252A30);
                cbg.setCornerRadius(14f * d);
                cbg.setStroke((int) (1f * d), 0xFF3A434E);
                chip.setBackground(cbg);
                chip.setOnClickListener(v -> {
                    String path = s.getAbsolutePath().replace("'", "'\\''");
                    etCmd.setText(s.canExecute() ? ("'" + path + "'") : ("bash '" + path + "'"));
                    etCmd.setSelection(etCmd.getText().length());
                });
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.rightMargin = (int) (6 * d);
                chipRow.addView(chip, clp);
            }
            hsv.addView(chipRow);
            root.addView(hsv);
        }

        // Auto-execute (Enter) switch
        LinearLayout enterRow = new LinearLayout(activity);
        enterRow.setOrientation(LinearLayout.HORIZONTAL);
        enterRow.setGravity(Gravity.CENTER_VERTICAL);
        enterRow.setPadding(0, (int) (12 * d), 0, (int) (10 * d));
        TextView enterLbl = new TextView(activity);
        enterLbl.setText("Auto-execute (press Enter immediately)");
        enterLbl.setTextColor(0xFFECEFF1);
        enterLbl.setTextSize(13f);
        enterRow.addView(enterLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        SwitchCompat swEnter = new SwitchCompat(activity);
        swEnter.setChecked(isCustomAutoEnter(activity, tapCount));
        enterRow.addView(swEnter);
        root.addView(enterRow);

        // Action buttons
        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button cancelBtn = new Button(activity);
        cancelBtn.setText("Cancel");
        cancelBtn.setAllCaps(false);
        cancelBtn.setTextColor(0xFFECEFF1);
        GradientDrawable cancelBg = new GradientDrawable();
        cancelBg.setColor(0xFF2B313B);
        cancelBg.setCornerRadius(999f * d);
        cancelBtn.setBackground(cancelBg);
        btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, (int) (42 * d), 1f));

        Button saveBtn = new Button(activity);
        saveBtn.setText("Save & Bind");
        saveBtn.setAllCaps(false);
        saveBtn.setTextColor(palette.onContainer);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(palette.primary);
        saveBg.setCornerRadius(999f * d);
        saveBtn.setBackground(saveBg);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0, (int) (42 * d), 1f);
        saveLp.leftMargin = (int) (8 * d);
        btnRow.addView(saveBtn, saveLp);

        root.addView(btnRow);

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
            .setView(root)
            .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        saveBtn.setOnClickListener(v -> {
            String cmd = etCmd.getText() != null ? etCmd.getText().toString().trim() : "";
            if (cmd.isEmpty()) {
                Toast.makeText(activity, "Please enter a command or script path", Toast.LENGTH_SHORT).show();
                return;
            }
            setCustomCommand(activity, tapCount, cmd, swEnter.isChecked());
            Toast.makeText(activity, gestureLabel + " bound to: " + cmd, Toast.LENGTH_SHORT).show();
            dialog.dismiss();
            if (onUpdated != null) onUpdated.run();
        });

        StudioFontHelper.applyGlobalFont(activity, root);
        dialog.show();
    }

    @NonNull
    private static List<File> discoverLocalScripts() {
        List<File> out = new ArrayList<>();
        String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
        File[] dirs = new File[] {
            new File(home, ".shortcuts"),
            new File(home, "bin"),
            new File(home),
            new File(home, ".termux")
        };
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase(Locale.US);
                boolean isScript = n.endsWith(".sh") || (dir.getName().equals(".shortcuts") && !n.startsWith("."));
                if (isScript && out.size() < 20) {
                    out.add(f);
                }
            }
        }
        return out;
    }
}
