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

/**
 * Built-in {@link JobService} backing {@code termux-job-scheduler} natively inside Termux Studio.
 */
public final class StudioApiJobService extends JobService {

    private static final String LOG_TAG = "StudioApiJobService";
    public static final String EXTRA_SCRIPT_PATH = "script_path";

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
            //noinspection ResultOfMethodCallIgnored
            script.setExecutable(true, false);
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
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to dispatch scheduled job #" + params.getJobId() + ": " + t.getMessage());
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
