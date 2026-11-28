package com.termux.app.custom;

import android.app.admin.DeviceAdminReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import androidx.annotation.NonNull;

public class StudioDeviceAdminReceiver extends DeviceAdminReceiver {

    public static ComponentName getComponentName(@NonNull Context context) {
        return new ComponentName(context.getApplicationContext(), StudioDeviceAdminReceiver.class);
    }

    @Override
    public void onEnabled(@NonNull Context context, @NonNull Intent intent) {
        super.onEnabled(context, intent);
        StudioAdminPrivilegeController.broadcastAdminStateChanged(context);
        Toast.makeText(context, "Admin privileges granted", Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onDisabled(@NonNull Context context, @NonNull Intent intent) {
        super.onDisabled(context, intent);
        StudioAdminPrivilegeController.broadcastAdminStateChanged(context);
        Toast.makeText(context, "Admin privileges revoked", Toast.LENGTH_SHORT).show();
    }
}
