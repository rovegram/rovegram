package org.telegram.ui.ActionBar;

/** Deterministic foreground/surface math for preset controls; no Android or account dependency. */
public final class RovegramReadabilityPolicy {
    private RovegramReadabilityPolicy() {}

    public static boolean isPreset(String key) {
        return (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "Still").equals(key) || (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "StillNight").equals(key) || (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "Mist").equals(key) ||
                (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "MistNight").equals(key);
    }

    public static int blend(int base, int overlay, float amount) {
        amount = Math.max(0f, Math.min(1f, amount));
        int result = 0xff000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            result |= Math.round(((base >> shift) & 255) * (1f - amount) + ((overlay >> shift) & 255) * amount)
                      << shift;
        }
        return result;
    }

    private static double luminance(int color) {
        double result = 0;
        double[] weights = {.0722, .7152, .2126};
        for (int shift = 0; shift <= 16; shift += 8) {
            double value = ((color >> shift) & 255) / 255.0;
            result += (value <= .04045 ? value / 12.92 : Math.pow((value + .055) / 1.055, 2.4)) * weights[shift / 8];
        }
        return result;
    }

    public static double contrast(int foreground, int background) {
        double a = luminance(foreground), b = luminance(background);
        return (Math.max(a, b) + .05) / (Math.min(a, b) + .05);
    }

    /** Keep actual protocol semantic hue, with enough margin for white labels on the opaque plate. */
    public static int buttonSurface(int neutral, int semantic) {
        int color = semantic == 0 ? neutral : blend(neutral, semantic, .7f);
        if (contrast(0xffffffff, color) >= 4.7)
            return color;
        int low = 0, high = 255;
        while (low < high) {
            int middle = (low + high) / 2;
            if (contrast(0xffffffff, blend(color, 0xff000000, middle / 255f)) >= 4.7)
                high = middle;
            else
                low = middle + 1;
        }
        return blend(color, 0xff000000, high / 255f);
    }

    public static int pressedSurface(int surface, float pressed) {
        return blend(surface, 0xff000000, .10f * Math.max(0f, Math.min(1f, pressed)));
    }
}
