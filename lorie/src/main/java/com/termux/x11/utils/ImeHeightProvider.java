package com.termux.x11.utils;

import static android.os.Build.VERSION.SDK_INT;

import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Build.VERSION_CODES;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.PopupWindow;

import androidx.annotation.NonNull;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsAnimationCompat;
import androidx.core.view.WindowInsetsCompat;

import com.termux.x11.MainActivity;

import java.util.List;

public class ImeHeightProvider {
    // Reports the soft keyboard height so the activity window never has to resize for it.
    // WindowInsetsCompat.Type.ime() is reliable since API 30; below that the height comes from
    // an invisible zero-width PopupWindow which declares ADJUST_RESIZE and is resized by the system
    // in the activity's stead.

    public static void assistActivity(MainActivity activity) {
        FrameLayout content = activity.findViewById(android.R.id.content);

        if (SDK_INT >= VERSION_CODES.R) {
            View decor = activity.getWindow().getDecorView();
            ViewCompat.setOnApplyWindowInsetsListener(decor, (v, insets) -> {
                int rawBottom = insets.isVisible(WindowInsetsCompat.Type.ime())
                        ? insets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0;
                reportApi30(activity, content, rawBottom, insets);
                return ViewCompat.onApplyWindowInsets(v, insets);
            });
            ViewCompat.setWindowInsetsAnimationCallback(decor,
                    new WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                        @NonNull
                        @Override
                        public WindowInsetsCompat onProgress(@NonNull WindowInsetsCompat insets,
                                                             @NonNull List<WindowInsetsAnimationCompat> runningAnimations) {
                            int rawBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
                            reportApi30(activity, content, rawBottom, insets);
                            return insets;
                        }

                        @Override
                        public void onEnd(@NonNull WindowInsetsAnimationCompat animation) {
                            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(decor);
                            if (rootInsets != null) {
                                int rawBottom = rootInsets.isVisible(WindowInsetsCompat.Type.ime())
                                        ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0;
                                reportApi30(activity, content, rawBottom, rootInsets);
                            }
                        }
                    });
            return;
        }

        View sensor = new View(activity);
        PopupWindow popup = new PopupWindow(sensor, 0, WindowManager.LayoutParams.MATCH_PARENT);
        popup.setBackgroundDrawable(new ColorDrawable(0));
        popup.setFocusable(false);
        popup.setTouchable(false);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                popup.showAtLocation(content, Gravity.NO_GRAVITY, 0, 0);
            }

            @Override public void onViewDetachedFromWindow(View v) {
                popup.dismiss();
            }
        });

        sensor.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect visibleFrame = new Rect();
            sensor.getWindowVisibleDisplayFrame(visibleFrame);

            DisplayMetrics metrics = new DisplayMetrics();
            activity.getRealMetrics(metrics);

            reportLegacy(activity, content, metrics.heightPixels - visibleFrame.bottom, ViewCompat.getRootWindowInsets(content));
        });
    }

    private static void reportApi30(MainActivity activity, FrameLayout content, int bottom, WindowInsetsCompat insets) {
        View child = content.getChildAt(0);
        int imeHeight = 0;
        if (!SamsungDexUtils.checkDeXEnabled(activity) && !activity.isInPictureInPictureMode()) {
            int navBottom = (insets != null && child != null && child.getFitsSystemWindows())
                    ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : 0;
            imeHeight = Math.max(0, bottom - navBottom);
        }
        activity.setImeHeight(imeHeight);
    }

    // Legacy (< API 30) popup measurement from bottom of screen.
    private static void reportLegacy(MainActivity activity, FrameLayout content, int bottom, WindowInsetsCompat insets) {
        View child = content.getChildAt(0);
        int imeHeight = 0;
        if (activity.hasWindowFocus() && !SamsungDexUtils.checkDeXEnabled(activity) && !activity.isInPictureInPictureMode()) {
            int navBottom = (insets != null && child != null && child.getFitsSystemWindows())
                    ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : 0;
            imeHeight = Math.max(0, bottom - navBottom);
        }
        activity.setImeHeight(imeHeight);
    }
}
