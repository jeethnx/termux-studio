package com.termux.app.terminal;

import android.annotation.SuppressLint;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.custom.StudioAiAppOptimizer;
import com.termux.app.custom.StudioDialogs;
import com.termux.app.custom.StudioFontHelper;
import com.termux.app.custom.StudioPrefsManager;
import com.termux.app.custom.StudioThemeEngine;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class TermuxSessionsListViewController extends ArrayAdapter<TermuxSession> implements AdapterView.OnItemClickListener, AdapterView.OnItemLongClickListener {

    final TermuxActivity mActivity;
    private static final Set<String> sPausedSessions = new HashSet<>();
    private static final long STATUS_CACHE_TTL_MS = 750L;
    private static final Map<Integer, CachedPidStatus> sPidStatusCache = new ConcurrentHashMap<>();

    private static final class CachedPidStatus {
        final String status;
        final long tsMs;

        CachedPidStatus(String status, long tsMs) {
            this.status = status;
            this.tsMs = tsMs;
        }
    }

    /** Drop per-session UI state for a session that has been deleted. */
    public static void forgetSession(@NonNull String sessionHandle) {
        sPausedSessions.remove(sessionHandle);
    }

    final StyleSpan boldSpan = new StyleSpan(Typeface.BOLD);
    final StyleSpan italicSpan = new StyleSpan(Typeface.ITALIC);

    public TermuxSessionsListViewController(TermuxActivity activity, List<TermuxSession> sessionList) {
        super(activity.getApplicationContext(), R.layout.item_terminal_sessions_list, sessionList);
        this.mActivity = activity;
        sortStarredSessions();
    }

    public void sortStarredSessions() {
        sort((s1, s2) -> {
            boolean star1 = isStarred(s1);
            boolean star2 = isStarred(s2);
            if (star1 && !star2) return -1;
            if (!star1 && star2) return 1;
            return 0;
        });
    }

    private boolean isStarred(TermuxSession session) {
        if (session == null || session.getTerminalSession() == null) return false;
        return StudioPrefsManager.isSessionStarred(mActivity, session.getTerminalSession().mHandle);
    }

    @SuppressLint("SetTextI18n")
    @NonNull
    @Override
    public View getView(int position, View convertView, @NonNull ViewGroup parent) {
        View sessionRowView = convertView;
        if (sessionRowView == null) {
            LayoutInflater inflater = mActivity.getLayoutInflater();
            sessionRowView = inflater.inflate(R.layout.item_terminal_sessions_list, parent, false);
        }

        View pillView = sessionRowView.findViewById(R.id.session_pill_container);
        if (pillView == null) pillView = sessionRowView;
        ImageView starIcon = sessionRowView.findViewById(R.id.session_star_icon);
        TextView sessionTitleView = sessionRowView.findViewById(R.id.session_title);
        TextView sessionStatusBadge = sessionRowView.findViewById(R.id.session_status_badge);

        TermuxSession termuxSession = getItem(position);
        if (termuxSession == null || termuxSession.getTerminalSession() == null) {
            applySessionPill(pillView, false);
            sessionTitleView.setText("null session");
            return sessionRowView;
        }

        TerminalSession sessionAtRow = termuxSession.getTerminalSession();

        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

        // Selected = the session currently attached to the TerminalView (or the ListView checked row).
        boolean selected = sessionAtRow == mActivity.getCurrentSession()
            || (parent instanceof ListView && ((ListView) parent).isItemChecked(position));
        int contentColor = applySessionPill(pillView, selected);

        // Star indicator
        boolean starred = StudioPrefsManager.isSessionStarred(mActivity, sessionAtRow.mHandle);
        if (starIcon != null) {
            starIcon.setVisibility(starred ? View.VISIBLE : View.GONE);
            starIcon.setImageTintList(ColorStateList.valueOf(selected ? contentColor : palette.primary));
        }

        String name = sessionAtRow.mSessionName;
        String rawTitle = sessionAtRow.getTitle();
        String cwd = sessionAtRow.getCwd();
        String sessionTitle = (!TextUtils.isEmpty(rawTitle) || !TextUtils.isEmpty(cwd))
            ? StudioAiAppOptimizer.deriveSmartSessionTitle(rawTitle, cwd)
            : "";
        if ("shell".equalsIgnoreCase(sessionTitle) && TextUtils.isEmpty(rawTitle) && TextUtils.isEmpty(cwd)) {
            sessionTitle = "";
        }

        // Clean bold index without [1] brackets; always label native Termux sessions "TERMUX" in all caps
        String numberPart = (position + 1) + "  ";
        String sessionNamePart;
        if (TextUtils.isEmpty(name) || "Termux".equalsIgnoreCase(name.trim())) {
            sessionNamePart = "TERMUX";
        } else if ("Termux (Failsafe)".equalsIgnoreCase(name.trim())) {
            sessionNamePart = "TERMUX (FAILSAFE)";
        } else {
            sessionNamePart = name;
        }
        String sessionTitlePart = (TextUtils.isEmpty(sessionTitle) ? "" : ((sessionNamePart.isEmpty() ? "" : "\n") + sessionTitle));

        String fullSessionTitle = numberPart + sessionNamePart + sessionTitlePart;
        SpannableString fullSessionTitleStyled = new SpannableString(fullSessionTitle);
        fullSessionTitleStyled.setSpan(boldSpan, 0, numberPart.length() + sessionNamePart.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        fullSessionTitleStyled.setSpan(italicSpan, numberPart.length() + sessionNamePart.length(), fullSessionTitle.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        sessionTitleView.setText(fullSessionTitleStyled);

        boolean sessionRunning = sessionAtRow.isRunning();
        if (sessionRunning) {
            sessionTitleView.setPaintFlags(sessionTitleView.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
        } else {
            sessionTitleView.setPaintFlags(sessionTitleView.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        ColorStateList color = sessionRunning || sessionAtRow.getExitStatus() == 0
            ? ColorStateList.valueOf(contentColor)
            : ColorStateList.valueOf(ContextCompat.getColor(mActivity, R.color.status_inactive));
        sessionTitleView.setTextColor(color);

        // Live Idle / Active / Paused / Exited Indicator (single cached /proc/<pid>/stat read)
        boolean isPaused = sPausedSessions.contains(sessionAtRow.mHandle);
        String status = sessionRunning ? getSessionStatus(sessionAtRow.getPid(), isPaused) : "Exited";
        if (sessionStatusBadge != null) {
            sessionStatusBadge.setText(status);
            if ("Active".equalsIgnoreCase(status)) {
                sessionStatusBadge.setTextColor(palette.primary);
            } else if ("Paused".equalsIgnoreCase(status)) {
                sessionStatusBadge.setTextColor(0xFFFFB74D); // Soft orange
            } else if ("Exited".equalsIgnoreCase(status)) {
                sessionStatusBadge.setTextColor(0xFFEF5350); // Muted coral red
            } else {
                sessionStatusBadge.setTextColor(0xFF7E8A97); // Subtle gray
            }
        }

        // Font: re-applied on every bind so recycled rows always use the selected studio_ui_font.
        StudioFontHelper.applyGlobalFont(mActivity, sessionRowView);

        return sessionRowView;
    }

    /**
     * Builds a true stadium pill for the row (corner radius 999 is clamped to height / 2) and clips
     * the row to its outline so nothing bleeds past the curve. Returns the content (text/icon) color.
     * <ul>
     *   <li>Selected: colorPrimaryContainer fill + 2dp colorPrimary stroke, colorOnPrimaryContainer content.</li>
     *   <li>Unselected: #252A30 (charcoal_surface_high) fill, no border, #ECEFF1 content.</li>
     * </ul>
     */
    private int applySessionPill(@NonNull View pillView, boolean selected) {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(999f);

        int contentColor;
        if (selected) {
            int container = MaterialColors.getColor(mActivity,
                com.google.android.material.R.attr.colorPrimaryContainer, palette.container);
            int primary = MaterialColors.getColor(mActivity,
                androidx.appcompat.R.attr.colorPrimary, palette.primary);
            contentColor = MaterialColors.getColor(mActivity,
                com.google.android.material.R.attr.colorOnPrimaryContainer, palette.onContainer);
            pill.setColor(container);
            pill.setStroke(StudioThemeEngine.dpToPx(mActivity, 2), primary);
        } else {
            pill.setColor(ContextCompat.getColor(mActivity, R.color.charcoal_surface_high));
            pill.setStroke(0, Color.TRANSPARENT);
            contentColor = ContextCompat.getColor(mActivity, R.color.text_primary_charcoal);
        }

        // Ripple without a mask layer is masked by the pill itself, so press feedback stays inside the curve.
        int rippleColor = (contentColor & 0x00FFFFFF) | 0x33000000;
        pillView.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), pill, null));
        pillView.setClipToOutline(true);
        pillView.setActivated(selected);
        return contentColor;
    }

    @Override
    public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
        TermuxSession clickedSession = getItem(position);
        if (clickedSession != null && clickedSession.getTerminalSession() != null) {
            mActivity.getTermuxTerminalSessionClient().setCurrentSession(clickedSession.getTerminalSession());
        }
        mActivity.getDrawer().closeDrawers();
    }

    @Override
    public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
        final TermuxSession selectedSession = getItem(position);
        if (selectedSession == null || selectedSession.getTerminalSession() == null) return false;

        final TerminalSession terminalSession = selectedSession.getTerminalSession();
        final String sessionHandle = terminalSession.mHandle;
        final boolean isStarred = StudioPrefsManager.isSessionStarred(mActivity, sessionHandle);
        final boolean isPaused = sPausedSessions.contains(sessionHandle);

        BottomSheetDialog dialog = new BottomSheetDialog(mActivity, R.style.TermuxBottomSheetDialogTheme);
        LinearLayout layout = new LinearLayout(mActivity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = StudioThemeEngine.dpToPx(mActivity, 20);
        layout.setPadding(pad, pad, pad, pad + StudioThemeEngine.dpToPx(mActivity, 8));

        MaterialButton starBtn = StudioDialogs.pillButton(mActivity,
            mActivity.getString(isStarred ? R.string.action_unstar_session : R.string.action_star_session), R.drawable.ic_star);
        starBtn.setIconTint(null); // keep the gold star icon
        starBtn.setOnClickListener(v -> {
            StudioPrefsManager.setSessionStarred(mActivity, sessionHandle, !isStarred);
            sortStarredSessions();
            notifyDataSetChanged();
            dialog.dismiss();
        });
        layout.addView(starBtn);

        MaterialButton pauseBtn = StudioDialogs.pillButton(mActivity,
            mActivity.getString(isPaused ? R.string.action_resume_activity : R.string.action_pause_activity), 0);
        pauseBtn.setOnClickListener(v -> {
            int pid = terminalSession.getPid();
            int tpgid = getForegroundProcessGroupId(pid);
            if (tpgid > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    if (isPaused) {
                        Os.kill(-tpgid, OsConstants.SIGCONT);
                        sPausedSessions.remove(sessionHandle);
                        Toast.makeText(mActivity, "Resumed activity", Toast.LENGTH_SHORT).show();
                    } else {
                        Os.kill(-tpgid, OsConstants.SIGSTOP);
                        sPausedSessions.add(sessionHandle);
                        Toast.makeText(mActivity, "Paused activity (SIGSTOP)", Toast.LENGTH_SHORT).show();
                    }
                } catch (Throwable t) {
                    Toast.makeText(mActivity, "Process control failed: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                }
            } else {
                Toast.makeText(mActivity, "No active foreground process to control", Toast.LENGTH_SHORT).show();
            }
            notifyDataSetChanged();
            dialog.dismiss();
        });
        layout.addView(pauseBtn);

        MaterialButton renameBtn = StudioDialogs.pillButton(mActivity,
            mActivity.getString(R.string.title_rename_session), 0);
        renameBtn.setOnClickListener(v -> {
            dialog.dismiss();
            mActivity.getTermuxTerminalSessionClient().renameSession(terminalSession);
        });
        layout.addView(renameBtn);

        // Delete Session: kill the process, drop the session; a fresh default session replaces the last one.
        MaterialButton deleteBtn = StudioDialogs.pillButton(mActivity,
            mActivity.getString(R.string.action_delete_session), R.drawable.ic_close);
        deleteBtn.setOnClickListener(v -> {
            dialog.dismiss();
            sPausedSessions.remove(sessionHandle);
            mActivity.getTermuxTerminalSessionClient().deleteSession(terminalSession);
        });
        layout.addView(deleteBtn);

        dialog.setContentView(layout);
        dialog.show();
        StudioFontHelper.applyToDialog(mActivity, dialog);
        return true;
    }

    public static String getSessionStatus(int pid, boolean isPaused) {
        if (isPaused) return "Paused";
        if (pid <= 0) return "Idle";
        long now = android.os.SystemClock.elapsedRealtime();
        CachedPidStatus cached = sPidStatusCache.get(pid);
        if (cached != null && (now - cached.tsMs) < STATUS_CACHE_TTL_MS) {
            return cached.status;
        }
        // Single /proc/<pid>/stat read extracts both pgrp (index 2) and tpgid (index 5)
        String status = "Idle";
        String content = readStatLine(pid);
        if (content != null) {
            try {
                int lastParen = content.lastIndexOf(')');
                if (lastParen != -1 && lastParen + 2 < content.length()) {
                    String[] fields = content.substring(lastParen + 2).trim().split("\\s+");
                    if (fields.length > 5) {
                        int pgrp = Integer.parseInt(fields[2]);
                        int tpgid = Integer.parseInt(fields[5]);
                        if (pgrp > 0 && tpgid > 0 && tpgid != pgrp) {
                            status = "Active";
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (sPidStatusCache.size() > 64) sPidStatusCache.clear();
        sPidStatusCache.put(pid, new CachedPidStatus(status, now));
        return status;
    }

    private static String readStatLine(int pid) {
        if (pid <= 0) return null;
        File statFile = new File("/proc/" + pid + "/stat");
        if (!statFile.exists()) return null;
        try (BufferedReader reader = new BufferedReader(new FileReader(statFile))) {
            return reader.readLine();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static int getProcessGroupId(int pid) {
        String content = readStatLine(pid);
        if (content == null) return -1;
        try {
            int lastParen = content.lastIndexOf(')');
            if (lastParen != -1 && lastParen + 2 < content.length()) {
                String rest = content.substring(lastParen + 2).trim();
                String[] fields = rest.split("\\s+");
                if (fields.length > 2) {
                    return Integer.parseInt(fields[2]);
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    public static int getForegroundProcessGroupId(int pid) {
        String content = readStatLine(pid);
        if (content == null) return -1;
        try {
            int lastParen = content.lastIndexOf(')');
            if (lastParen != -1 && lastParen + 2 < content.length()) {
                String rest = content.substring(lastParen + 2).trim();
                String[] fields = rest.split("\\s+");
                if (fields.length > 5) {
                    return Integer.parseInt(fields[5]);
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }
}
