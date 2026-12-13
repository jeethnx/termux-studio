package com.termux.app.custom;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;

import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Built-in {@link JobService} backing {@code termux-job-scheduler} natively inside Termux Studio.
 * <p>
 * On Android 12+ (API 31+), background {@link JobService} instances cannot always start a
 * foreground service ({@code ForegroundServiceStartNotAllowedException}). If starting
 * {@link TermuxService} is blocked by OS background restrictions, this service automatically falls
 * back to running the script directly on a managed background worker thread with bridges active.
 */
public final class StudioApiJobService extends JobService {

    private static final String LOG_TAG = "StudioApiJobService";
    public static final String EXTRA_SCRIPT_PATH = "script_path";

    private static final ExecutorService sJobExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "StudioApiJob-exec");
        t.setDaemon(true);
        return t;
    });

    @Override
    public boolean onStartJob(JobParameters params) {
        if (params == null) return false;
        PersistableBundle extras = params.getExtras();
        String scriptPath = extras != null ? extras.getString(EXTRA_SCRIPT_PATH) : null;
        if (scriptPath == null || scriptPath.trim().isEmpty()) {
            Logger.logWarn(LOG_TAG, "Job " + params.getJobId() + " has no script_path");
            return false;
        }

        File script = new File(scriptPath);
        if (!script.isFile()) {
            Logger.logWarn(LOG_TAG, "Job " + params.getJobId() + " script not found: " + scriptPath);
            return false;
        }
        if (!script.canExecute()) {
            try {
                android.system.Os.chmod(script.getAbsolutePath(), 0700);
            } catch (Throwable ignored) {
                //noinspection ResultOfMethodCallIgnored
                script.setExecutable(true, true);
            }
        }

        try {
            Intent executeIntent = new Intent(this, TermuxService.class);
            executeIntent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
            executeIntent.setData(Uri.fromFile(script));
            executeIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_RUNNER, Runner.APP_SHELL.getName());
            executeIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_WORKDIR, TermuxConstants.TERMUX_HOME_DIR_PATH);
            executeIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_COMMAND_LABEL, "Termux Job #" + params.getJobId());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(executeIntent);
            } else {
                startService(executeIntent);
            }
            Logger.logInfo(LOG_TAG, "Dispatched scheduled job #" + params.getJobId() + ": " + scriptPath);
            return false;
        } catch (Throwable t) {
            // Android 12+ background FGS restriction fallback: execute directly while holding JobService wake lock
            Logger.logWarn(LOG_TAG, "FGS blocked for job #" + params.getJobId()
                + " (" + t.getClass().getSimpleName() + "); running via direct fallback");
            final int jobId = params.getJobId();
            sJobExecutor.execute(() -> {
                try {
                    StudioNativeServices.ensureStartedBlocking(getApplicationContext());
                    runDirectFallback(script, jobId);
                } finally {
                    jobFinished(params, false);
                }
            });
            return true;
        }
    }

    private void runDirectFallback(File script, int jobId) {
        try {
            File sh = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
            String shellPath = sh.canExecute() ? sh.getAbsolutePath() : "/system/bin/sh";
            ProcessBuilder pb = new ProcessBuilder(shellPath, script.getAbsolutePath());
            pb.directory(new File(TermuxConstants.TERMUX_HOME_DIR_PATH));
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            env.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            env.put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":/system/bin:/system/xbin");
            Process proc = pb.start();
            try (InputStream is = proc.getInputStream()) {
                byte[] sink = new byte[4096];
                while (is.read(sink) != -1) { /* drain to avoid pipe deadlock */ }
            } catch (Throwable ignored) {}
            int exit = proc.waitFor();
            Logger.logInfo(LOG_TAG, "Direct fallback job #" + jobId + " exited with " + exit);
        } catch (Throwable e) {
            Logger.logWarn(LOG_TAG, "Direct fallback job #" + jobId + " failed: " + e.getMessage());
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
