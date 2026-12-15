package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Paint;
import android.util.TypedValue;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;

/** Metrics for the three root tabs and app-owned settings, without changing chat typography. */
public final class RovegramAdaptiveUi {
    private RovegramAdaptiveUi() {}

    // App-owned controls only. Circular avatars, bottom navigation capsules and chat bubble settings stay native.
    public static final int ICON_RADIUS = 8;
    public static final int POPUP_RADIUS = 16;
    public static final int ROW_MIN_HEIGHT = 52;
    public static final int ROW_DETAIL_MIN_HEIGHT = 64;
    public static final int ROW_VERTICAL_PADDING = 12;
    private static float lastFontPixels = -1, lastDensity = -1;
    private static int lastConfiguration, lastBarHeight;

    public static float sp(Context context, float size) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, context.getResources().getDisplayMetrics());
    }

    public static synchronized int mainTabsHeightDp() {
        Context context = ApplicationLoader.applicationContext;
        if (context == null)
            return 56;
        float fontPixels = sp(context, 12);
        float density = AndroidUtilities.density;
        int configuration = context.getResources().getConfiguration().hashCode();
        if (fontPixels == lastFontPixels && density == lastDensity && configuration == lastConfiguration)
            return lastBarHeight;
        Paint paint = new Paint();
        paint.setTextSize(fontPixels);
        Paint.FontMetrics metrics = paint.getFontMetrics();
        lastBarHeight = Math.max(56, (int)Math.ceil(42.34f + (metrics.bottom - metrics.top) / density));
        lastFontPixels = fontPixels;
        lastDensity = density;
        lastConfiguration = configuration;
        return lastBarHeight;
    }

    /** Adapter fill callbacks run before the identity TextViews are constructed. */
    public static int identityHeaderHeightDp(Paint title, Paint subtitle) {
        if (title == null || subtitle == null)
            return 164;
        Paint.FontMetrics titleMetrics = title.getFontMetrics();
        Paint.FontMetrics subtitleMetrics = subtitle.getFontMetrics();
        float height = AndroidUtilities.dp(106 + 12) + (float)Math.ceil(titleMetrics.bottom - titleMetrics.top) +
                       (float)Math.ceil(subtitleMetrics.bottom - subtitleMetrics.top);
        return Math.max(164, (int)Math.ceil(height / AndroidUtilities.density));
    }

    public static int mainTabsWidthDp(Context context) {
        return Math.max(344, Math.min(560, (int)Math.ceil(344 * sp(context, 12) / AndroidUtilities.dp(12))));
    }

    public static int popupWidthDp(Context context) {
        return Math.max(1, Math.min(320, context.getResources().getConfiguration().screenWidthDp - 32));
    }
}
