package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Material 3 GUI aligned 1:1 with the official upstream {@code termux-change-repo} CLI:
 * <ul>
 *   <li>Writes the exact {@code $PREFIX/etc/termux/chosen_mirrors} symlink used by {@code pkg}
 *       (including {@code .../mirrors/all} for "All mirrors", region directories for mirror groups,
 *       and individual mirror definition files for single mirrors).</li>
 *   <li>Reads mirror descriptions from line 2 of each mirror file just like upstream.</li>
 *   <li>Runs {@code TERMUX_APP_PACKAGE_MANAGER=apt pkg --check-mirror update} first so {@code pkg}
 *       rewrites {@code sources.list}, {@code root.list}, and {@code x11.list} from
 *       {@code chosen_mirrors} and refreshes APT metadata cleanly.</li>
 * </ul>
 */
public final class StudioRepoChanger {

    private static final String LOG_TAG = "StudioRepoChanger";
    private static final String REASON_REPO = "repo_change";

    private static final String[][] MIRROR_GROUPS = new String[][]{
        {"All mirrors", "All in the entire world", "all"},
        {"Mirrors in Asia", "All in Asia (excl. Chinese Mainland and Russia)", "asia"},
        {"Mirrors in Chinese Mainland", "All in Chinese Mainland", "chinese_mainland"},
        {"Mirrors in Europe", "All in Europe", "europe"},
        {"Mirrors in North America", "All in North America", "north_america"},
        {"Mirrors in Oceania", "All in Oceania", "oceania"},
        {"Mirrors in Russia", "All in Russia", "russia"}
    };

    private StudioRepoChanger() {}

    public static void show(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        showStep1SelectMode(activity);
    }

    @NonNull
    private static String describeCurrentChosenMirror() {
        try {
            File chosenLink = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/chosen_mirrors");
            String target = android.system.Os.readlink(chosenLink.getAbsolutePath());
            if (target != null && !target.isEmpty()) {
                String basePrefix = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/mirrors").getAbsolutePath();
                if (target.equals(basePrefix + "/all") || target.equals(basePrefix)) {
                    return "Current: All mirrors (worldwide rotation)";
                }
                if (target.startsWith(basePrefix + "/")) {
                    return "Current: " + target.substring(basePrefix.length() + 1);
                }
                return "Current: " + new File(target).getName();
            }
        } catch (Throwable ignored) {}
        return "Current: Default rotation (no chosen_mirrors symlink)";
    }

    /** Step 1: Do you want to choose a mirror group or a single mirror? */
    private static void showStep1SelectMode(@NonNull Activity activity) {
        activity.runOnUiThread(() -> {
            float density = activity.getResources().getDisplayMetrics().density;
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

            LinearLayout root = createDialogRoot(activity, palette, density);
            addHeader(activity, root, "Termux Change Repo",
                "Do you want to choose a mirror group or a single mirror?\n" + describeCurrentChosenMirror(),
                palette, density);

            RadioGroup group = new RadioGroup(activity);
            group.setOrientation(RadioGroup.VERTICAL);

            int idGroup = View.generateViewId();
            int idSingle = View.generateViewId();

            RadioButton rbGroup = createRadioButton(activity, "Mirror group — Rotate between several mirrors (recommended)", idGroup);
            RadioButton rbSingle = createRadioButton(activity, "Single mirror — Choose a single mirror to use", idSingle);
            rbGroup.setChecked(true);

            group.addView(rbGroup);
            group.addView(rbSingle);
            root.addView(group);

            LinearLayout btnRow = new LinearLayout(activity);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.END);
            btnRow.setPadding(0, (int) (18 * density), 0, 0);

            Button cancelBtn = createStyledButton(activity, "Cancel", 0xFF2A2E35, 0xFFECEFF1, density);
            Button okBtn = createStyledButton(activity, "OK", palette.primary, 0xFF121417, density);

            LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * density));
            lpBtn.setMargins((int) (8 * density), 0, 0, 0);

            btnRow.addView(cancelBtn, lpBtn);
            btnRow.addView(okBtn, lpBtn);
            root.addView(btnRow);

            StudioFontHelper.applyGlobalFont(activity, root);

            AlertDialog dialog = buildTransparentDialog(activity, root);
            cancelBtn.setOnClickListener(v -> dialog.dismiss());
            okBtn.setOnClickListener(v -> {
                dialog.dismiss();
                if (rbGroup.isChecked()) {
                    showStep2aMirrorGroup(activity);
                } else {
                    showStep2bSingleMirror(activity);
                }
            });
            dialog.show();
        });
    }

    /** Step 2a: Which group of mirrors do you want to use? */
    private static void showStep2aMirrorGroup(@NonNull Activity activity) {
        activity.runOnUiThread(() -> {
            float density = activity.getResources().getDisplayMetrics().density;
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

            LinearLayout root = createDialogRoot(activity, palette, density);
            addHeader(activity, root, "Select Mirror Group",
                "Which group of mirrors do you want to use?", palette, density);

            ScrollView scroll = createBoundedScroll(activity, (int) (360 * density));
            LinearLayout list = new LinearLayout(activity);
            list.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(list);
            root.addView(scroll);

            AlertDialog dialog = buildTransparentDialog(activity, root);

            String currentTarget = readChosenMirrorTarget();
            File baseDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/mirrors");

            for (String[] g : MIRROR_GROUPS) {
                String pathName = g[2];
                String expectedTarget = new File(baseDir, pathName).getAbsolutePath();
                boolean isCurrent = expectedTarget.equals(currentTarget)
                    || ("all".equals(pathName) && baseDir.getAbsolutePath().equals(currentTarget));
                addOptionRow(activity, list, g[0], g[1], isCurrent, palette, density, v -> {
                    dialog.dismiss();
                    applyMirrorGroupSymlink(activity, pathName, g[0]);
                });
            }

            Button cancelBtn = createStyledButton(activity, "Cancel", 0xFF2A2E35, 0xFFECEFF1, density);
            LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * density));
            lpBtn.gravity = Gravity.END;
            lpBtn.setMargins(0, (int) (12 * density), 0, 0);
            cancelBtn.setOnClickListener(v -> dialog.dismiss());
            root.addView(cancelBtn, lpBtn);

            StudioFontHelper.applyGlobalFont(activity, root);
            dialog.show();
        });
    }

    /** Step 2b: Which single mirror do you want to use? */
    private static void showStep2bSingleMirror(@NonNull Activity activity) {
        activity.runOnUiThread(() -> {
            float density = activity.getResources().getDisplayMetrics().density;
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

            LinearLayout root = createDialogRoot(activity, palette, density);
            addHeader(activity, root, "Select Single Mirror",
                "Which single mirror do you want to use?", palette, density);

            ScrollView scroll = createBoundedScroll(activity, (int) (380 * density));
            LinearLayout list = new LinearLayout(activity);
            list.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(list);
            root.addView(scroll);

            AlertDialog dialog = buildTransparentDialog(activity, root);

            String currentTarget = readChosenMirrorTarget();
            List<MirrorItem> mirrors = discoverInstalledMirrors();
            if (mirrors.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("No mirror files found in $PREFIX/etc/termux/mirrors. Please ensure termux-tools is installed.");
                empty.setTextColor(0xFF9AA4B2);
                empty.setTextSize(13f);
                list.addView(empty);
            } else {
                for (MirrorItem item : mirrors) {
                    boolean isCurrent = item.file.getAbsolutePath().equals(currentTarget);
                    String sub = item.description.isEmpty() ? item.region : (item.description + "  (" + item.region + ")");
                    addOptionRow(activity, list, item.name, sub, isCurrent, palette, density, v -> {
                        dialog.dismiss();
                        applySingleMirrorSymlink(activity, item.file, item.name);
                    });
                }
            }

            Button cancelBtn = createStyledButton(activity, "Cancel", 0xFF2A2E35, 0xFFECEFF1, density);
            LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * density));
            lpBtn.gravity = Gravity.END;
            lpBtn.setMargins(0, (int) (12 * density), 0, 0);
            cancelBtn.setOnClickListener(v -> dialog.dismiss());
            root.addView(cancelBtn, lpBtn);

            StudioFontHelper.applyGlobalFont(activity, root);
            dialog.show();
        });
    }

    @Nullable
    private static String readChosenMirrorTarget() {
        try {
            File chosenLink = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/chosen_mirrors");
            return android.system.Os.readlink(chosenLink.getAbsolutePath());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void removeSymlinkOrFile(@NonNull File file) {
        try {
            android.system.Os.remove(file.getAbsolutePath());
        } catch (Throwable ignored) {
            try {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            } catch (Throwable ignored2) {}
        }
    }

    private static void applyMirrorGroupSymlink(@NonNull Activity activity, @NonNull String groupSubpath, @NonNull String groupName) {
        try {
            File baseDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/mirrors");
            // Matches upstream termux-change-repo EXACTLY:
            // "All mirrors" -> symlink to $MIRROR_BASE_DIR/all (recognized by `pkg` as all mirrors rotation)
            File target = new File(baseDir, groupSubpath);
            File chosenLink = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/chosen_mirrors");
            File parent = chosenLink.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();

            removeSymlinkOrFile(chosenLink);
            android.system.Os.symlink(target.getAbsolutePath(), chosenLink.getAbsolutePath());

            triggerPkgMirrorUpdateAsync(activity, groupName);
        } catch (Throwable t) {
            Toast.makeText(activity, "Failed changing mirror group: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private static void applySingleMirrorSymlink(@NonNull Activity activity, @NonNull File mirrorFile, @NonNull String mirrorName) {
        try {
            File chosenLink = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/chosen_mirrors");
            File parent = chosenLink.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();

            removeSymlinkOrFile(chosenLink);
            android.system.Os.symlink(mirrorFile.getAbsolutePath(), chosenLink.getAbsolutePath());

            triggerPkgMirrorUpdateAsync(activity, mirrorName);
        } catch (Throwable t) {
            Toast.makeText(activity, "Failed changing mirror: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Runs the exact upstream final step: {@code TERMUX_APP_PACKAGE_MANAGER=apt pkg --check-mirror update}
     * so {@code pkg} rewrites {@code sources.list}, {@code root.list}, and {@code x11.list} from
     * {@code chosen_mirrors}, verifies connectivity, and refreshes APT indices.
     */
    private static void triggerPkgMirrorUpdateAsync(@NonNull Activity activity, @NonNull String selectedLabel) {
        StudioLoadingOverlay.showGlobal(activity, REASON_REPO);
        Toast.makeText(activity, "Selected " + selectedLabel + " — checking mirror & updating APT\u2026", Toast.LENGTH_SHORT).show();

        java.util.concurrent.Executors.newSingleThreadExecutor().execute(() -> {
            int exitCode = -1;
            String lastLine = "";
            try {
                String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
                String cmd = "unset LD_PRELOAD; export PREFIX=\"" + prefix + "\" HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\" "
                    + "TMPDIR=\"$PREFIX/tmp\" LD_LIBRARY_PATH=\"$PREFIX/lib\" PATH=\"$PREFIX/bin:$PATH\" "
                    + "DEBIAN_FRONTEND=noninteractive TERMUX_APP_PACKAGE_MANAGER=apt; "
                    + "rm -f \"$PREFIX/etc/apt/sources.list.d/privacy.list\" \"$PREFIX/etc/apt/sources.list.d/tor.list\" "
                    + "\"$PREFIX/etc/apt/sources.list.d/game.list\" \"$PREFIX/etc/apt/sources.list.d/science.list\" "
                    + "\"$PREFIX/etc/apt/sources.list.d/unstable.list\" 2>/dev/null || true; "
                    + "if [ -x \"$PREFIX/bin/pkg\" ]; then "
                    + "  \"$PREFIX/bin/pkg\" --check-mirror update -y; "
                    + "else "
                    + "  apt-get update -y --allow-releaseinfo-change; "
                    + "fi";

                ProcessBuilder pb = new ProcessBuilder(prefix + "/bin/bash", "-c", cmd);
                pb.environment().put("PREFIX", prefix);
                pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                pb.environment().put("TMPDIR", prefix + "/tmp");
                pb.environment().put("LD_LIBRARY_PATH", prefix + "/lib");
                pb.environment().put("PATH", prefix + "/bin:" + System.getenv("PATH"));
                pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
                pb.environment().put("TERMUX_APP_PACKAGE_MANAGER", "apt");
                pb.redirectErrorStream(true);

                Process proc = pb.start();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) lastLine = trimmed;
                    }
                }
                exitCode = proc.waitFor();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "pkg --check-mirror update failed: " + t.getMessage());
                lastLine = String.valueOf(t.getMessage());
            }

            final int finalExit = exitCode;
            final String detail = lastLine;
            activity.runOnUiThread(() -> {
                StudioLoadingOverlay.hideGlobal(activity, REASON_REPO);
                if (finalExit == 0) {
                    Toast.makeText(activity, "Mirror updated to " + selectedLabel + " & APT lists refreshed!", Toast.LENGTH_LONG).show();
                } else {
                    StudioErrorLogManager.getInstance(activity).record(
                        StudioErrorLogManager.Severity.MEDIUM,
                        "termux-change-repo",
                        "Mirror update exited " + finalExit + ": " + detail);
                    Toast.makeText(activity, "Mirror set to " + selectedLabel + " (update returned " + finalExit + ")", Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    /** Discovers installed mirrors in exact upstream order, reading descriptions from line 2. */
    @NonNull
    private static List<MirrorItem> discoverInstalledMirrors() {
        List<MirrorItem> list = new ArrayList<>();
        File baseDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux/mirrors");

        File defaultFile = new File(baseDir, "default");
        if (defaultFile.isFile()) {
            list.add(new MirrorItem("default", "global", readMirrorDescription(defaultFile), defaultFile));
        }

        File mainPkgFile = new File(baseDir, "europe/packages.termux.dev");
        if (mainPkgFile.isFile()) {
            list.add(new MirrorItem("packages.termux.dev", "europe", readMirrorDescription(mainPkgFile), mainPkgFile));
        }

        String[] regions = new String[]{"asia", "chinese_mainland", "europe", "north_america", "oceania", "russia"};
        for (String reg : regions) {
            File regDir = new File(baseDir, reg);
            File[] files = regDir.isDirectory() ? regDir.listFiles() : null;
            if (files == null) continue;
            Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : files) {
                String name = f.getName();
                if (!f.isFile()) continue;
                if ("packages.termux.dev".equals(name)) continue;
                if (name.endsWith(".dpkg-old") || name.endsWith(".dpkg-new") || name.endsWith("~")) continue;
                list.add(new MirrorItem(name, reg, readMirrorDescription(f), f));
            }
        }
        return list;
    }

    /** Matches upstream {@code head -n 2 "$1" | tail -n 1 | cut -d" " -f2-}. */
    @NonNull
    private static String readMirrorDescription(@NonNull File mirrorFile) {
        try (BufferedReader br = new BufferedReader(new FileReader(mirrorFile))) {
            br.readLine(); // line 1
            String line2 = br.readLine();
            if (line2 != null) {
                int sp = line2.indexOf(' ');
                if (sp >= 0 && sp + 1 < line2.length()) {
                    return line2.substring(sp + 1).trim();
                }
                return line2.trim();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static final class MirrorItem {
        final String name;
        final String region;
        final String description;
        final File file;

        MirrorItem(String name, String region, String description, File file) {
            this.name = name;
            this.region = region;
            this.description = description;
            this.file = file;
        }
    }

    private static LinearLayout createDialogRoot(Activity activity, StudioThemeEngine.Palette palette, float density) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (22 * density), (int) (20 * density), (int) (22 * density), (int) (18 * density));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF161B22);
        bg.setCornerRadius(24f * density);
        bg.setStroke((int) (1.5f * density), palette.primary);
        root.setBackground(bg);
        return root;
    }

    private static void addHeader(Activity activity, LinearLayout root, String titleText, String subText,
                                  StudioThemeEngine.Palette palette, float density) {
        TextView title = new TextView(activity);
        title.setText(titleText);
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(palette.primary);
        title.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(title);

        TextView subtitle = new TextView(activity);
        subtitle.setText(subText);
        subtitle.setTextSize(12.5f);
        subtitle.setTextColor(0xFF9AA4B2);
        subtitle.setPadding(0, 0, 0, (int) (12 * density));
        root.addView(subtitle);
    }

    private static ScrollView createBoundedScroll(Activity activity, final int maxHeightPx) {
        ScrollView scroll = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST));
            }
        };
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private static AlertDialog buildTransparentDialog(Activity activity, View root) {
        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setView(root);
        AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        return dialog;
    }

    private static void addOptionRow(Activity activity, LinearLayout parent, String title, String subtitle,
                                     boolean isCurrent, StudioThemeEngine.Palette palette, float density,
                                     View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding((int) (14 * density), (int) (10 * density), (int) (14 * density), (int) (10 * density));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1F2428);
        bg.setCornerRadius(12f * density);
        if (isCurrent) {
            bg.setStroke((int) (1.5f * density), palette.primary);
        }
        row.setBackground(bg);

        TextView tvTitle = new TextView(activity);
        tvTitle.setText(isCurrent ? ("\u2713 " + title) : title);
        tvTitle.setTextColor(isCurrent ? palette.primary : 0xFFECEFF1);
        tvTitle.setTextSize(13.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(tvTitle);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(activity);
            tvSub.setText(subtitle);
            tvSub.setTextColor(0xFF9AA4B2);
            tvSub.setTextSize(11.5f);
            tvSub.setPadding(0, (int) (2 * density), 0, 0);
            row.addView(tvSub);
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, (int) (8 * density));
        parent.addView(row, lp);
        row.setOnClickListener(listener);
    }

    private static RadioButton createRadioButton(Context context, String text, int id) {
        RadioButton rb = new RadioButton(context);
        rb.setId(id);
        rb.setText(text);
        rb.setTextColor(0xFFECEFF1);
        rb.setTextSize(13f);
        rb.setPadding(12, 14, 12, 14);
        return rb;
    }

    private static Button createStyledButton(Context context, String label, int fillColor, int textColor, float density) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setTextColor(textColor);
        btn.setTextSize(12f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setAllCaps(false);
        btn.setPadding((int) (16 * density), 0, (int) (16 * density), 0);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(20f * density);
        btn.setBackground(bg);
        return btn;
    }
}
