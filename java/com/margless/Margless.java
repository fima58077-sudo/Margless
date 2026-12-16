package com.margless;

import android.content.Context;
import android.content.SharedPreferences;
import com.ss.android.ugc.aweme.ttp.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Margless: a small port of MargyT ideas (https://git.narez.xyz/narezany/MargyT)
 * to the TikTokModCloud plugin API.
 *
 *  - accent colour: moves TikTok's pink family onto a colour of your choice
 *  - region: answers the SIM / network questions with another country
 *  - feed: drops ads and posts that advertise themselves with a hashtag
 */
public final class Margless extends Plugin {

    // ---------------------------------------------------------------- presets

    private static final String[] ACCENT_NAMES = {
        "Оригинал", "Мята (как в MargyT)", "Синий", "Фиолетовый", "Оранжевый", "Зелёный"
    };
    private static final int[] ACCENT_RGB = {
        0, 0x8DD1B0, 0x4C8DF6, 0xA06CD5, 0xFF8A3D, 0x3DDC84
    };

    // name, ISO country, MCC+MNC, operator name
    private static final String[][] REGIONS = {
        {"Выключено", "", "", ""},
        {"Нидерланды", "nl", "20404", "Vodafone NL"},
        {"Германия", "de", "26201", "Telekom.de"},
        {"Великобритания", "gb", "23415", "Vodafone UK"},
        {"США", "us", "310260", "T-Mobile"},
        {"Франция", "fr", "20801", "Orange F"},
        {"Польша", "pl", "26001", "Plus"},
        {"Япония", "jp", "44010", "NTT DOCOMO"},
    };

    // hashtags that mean "this is an advert" (compared as whole words)
    private static final String[] AD_TAGS = {
        "#ad", "#ads", "#sponsored", "#sponsor", "#paidpartnership", "#promo",
        "#реклама", "#партнерство", "#партнёрство", "#спонсор"
    };

    // ------------------------------------------------------------------ state

    private static final String K_ACCENT = "accent";
    private static final String K_REGION = "region";
    private static final String K_ADS = "hide_ads";
    private static final String K_TAGS = "hide_tags";

    private static final float BRAND_H;
    private static final float BRAND_S;
    private static final float BRAND_V;
    /** how far (degrees of hue) from TikTok's pink a colour may be and still count as the pink family */
    private static final float HUE_WINDOW = 28f;

    static {
        float[] b = hsv(0xFE2C55);
        BRAND_H = b[0];
        BRAND_S = b[1];
        BRAND_V = b[2];
    }

    // read on hot paths, so plain volatile fields and no allocation
    private volatile boolean accentOn;
    private volatile float stepH = 0f, stepS = 1f, stepV = 1f;
    private volatile int regionIdx;
    private volatile boolean hideAds = true;
    private volatile boolean hideTags = true;

    private int accentIdx;

    private final Probe isAd = new Probe("isAd");
    private final Probe getDesc = new Probe("getDesc");

    // ------------------------------------------------------------------ hooks

    @Override
    public void onStart(Context context) {
        SharedPreferences p = host().prefs();
        accentIdx = clamp(p.getInt(K_ACCENT, 0), ACCENT_RGB.length);
        regionIdx = clamp(p.getInt(K_REGION, 0), REGIONS.length);
        hideAds = p.getBoolean(K_ADS, true);
        hideTags = p.getBoolean(K_TAGS, true);
        applyAccent(ACCENT_RGB[accentIdx]);

        host().addSettingsRow("Margless: цвет акцента",
                "Нажми, чтобы выбрать следующий цвет", this::cycleAccent);
        host().addSettingsRow("Margless: регион",
                "Нажми, чтобы выбрать следующую страну", this::cycleRegion);
        host().addSettingsRow("Margless: реклама в ленте",
                "Нажми, чтобы включить или выключить", this::toggleAds);
        host().addSettingsRow("Margless: скрытая реклама",
                "Посты с тегами вроде #ad и #реклама", this::toggleTags);
        host().addSettingsRow("Margless: о плагине",
                "Версия и благодарности", this::about);

        host().log("margless 0.1.0 started: accent=" + ACCENT_NAMES[accentIdx]
                + ", region=" + REGIONS[regionIdx][0]
                + ", ads=" + hideAds + ", tags=" + hideTags);
    }

    /** Hot path: no allocation, no logging. */
    @Override
    public int onColour(int c) {
        if (!accentOn) return c;

        int r = (c >> 16) & 255;
        int g = (c >> 8) & 255;
        int b = c & 255;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        int d = max - min;
        if (d == 0) return c; // grey, white, black

        float v = max / 255f;
        float s = d / (float) max;
        if (s < 0.2f || v < 0.3f) return c;

        float h = hue(r, g, b, max, d);
        float off = h - BRAND_H;
        if (off > 180f) off -= 360f;
        if (off < -180f) off += 360f;
        if (off > HUE_WINDOW || off < -HUE_WINDOW) return c; // cyan, photos, etc.

        h = (h + stepH + 360f) % 360f;
        s = Math.min(1f, s * stepS);
        v = Math.min(1f, v * stepV);
        return (c & 0xFF000000) | hsvToRgb(h, s, v);
    }

    @Override
    public String onRegion(String key, String value) {
        int i = regionIdx;
        if (i == 0 || key == null) return value;
        String[] r = REGIONS[i];
        switch (key) {
            case "sim_country":
            case "network_country":
                return r[1];
            case "sim_operator":
            case "network_operator":
                return r[2];
            case "sim_operator_name":
            case "network_operator_name":
                return r[3];
            default:
                return value;
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Override
    public List onFeed(List posts) {
        if (posts == null || (!hideAds && !hideTags)) return posts;
        ArrayList out = new ArrayList(posts.size());
        for (Object post : posts) {
            if (!shouldDrop(post)) out.add(post);
        }
        return out.size() == posts.size() ? posts : out;
    }

    // ----------------------------------------------------------- settings rows

    private void cycleAccent() {
        accentIdx = (accentIdx + 1) % ACCENT_RGB.length;
        applyAccent(ACCENT_RGB[accentIdx]);
        host().prefs().edit().putInt(K_ACCENT, accentIdx).apply();
        host().showWindow("Margless", "Цвет акцента: " + ACCENT_NAMES[accentIdx]
                + "\n\nЧасть картинок TikTok рисует из ресурсов и не перекрашивается, "
                + "остальное сменится на новых экранах.");
    }

    private void cycleRegion() {
        regionIdx = (regionIdx + 1) % REGIONS.length;
        host().prefs().edit().putInt(K_REGION, regionIdx).apply();
        host().showWindow("Margless", "Регион: " + REGIONS[regionIdx][0]
                + "\n\nЯзык интерфейса не меняется. Ленту это затрагивает после "
                + "перезапуска приложения. IP-адрес так не поменять, для него нужен VPN.");
    }

    private void toggleAds() {
        hideAds = !hideAds;
        host().prefs().edit().putBoolean(K_ADS, hideAds).apply();
        host().showWindow("Margless", "Реклама в ленте: " + (hideAds ? "скрывается" : "показывается"));
    }

    private void toggleTags() {
        hideTags = !hideTags;
        host().prefs().edit().putBoolean(K_TAGS, hideTags).apply();
        host().showWindow("Margless", "Скрытая реклама по тегам: " + (hideTags ? "скрывается" : "показывается"));
    }

    private void about() {
        host().showWindow("Margless 0.1.0",
                "Акцент, регион и фильтр рекламы.\n\n"
                + "Идеи взяты из MargyT (narezany, GPL-3.0 с доп. условиями): "
                + "https://git.narez.xyz/narezany/MargyT");
    }

    // ----------------------------------------------------------------- helpers

    private boolean shouldDrop(Object post) {
        if (hideAds && Boolean.TRUE.equals(isAd.call(post))) return true;
        if (hideTags) {
            Object desc = getDesc.call(post);
            if (desc instanceof String && hasAdTag((String) desc)) return true;
        }
        return false;
    }

    static boolean hasAdTag(String text) {
        if (text.indexOf('#') < 0) return false;
        for (String word : text.toLowerCase().split("[\\s,.;:!?()]+")) {
            for (String tag : AD_TAGS) {
                if (word.equals(tag)) return true;
            }
        }
        return false;
    }

    /**
     * Moves the whole pink family by the step that takes TikTok's brand pink
     * to the target: hue by difference, saturation and value by ratio.
     * Package-private and free of host() calls so it can be tested alone.
     */
    void applyAccent(int rgb) {
        if (rgb == 0) {
            accentOn = false;
            return;
        }
        float[] t = hsv(rgb);
        stepH = t[0] - BRAND_H;
        stepS = t[1] / BRAND_S;
        stepV = t[2] / BRAND_V;
        accentOn = true;
    }

    private static int clamp(int i, int size) {
        return (i < 0 || i >= size) ? 0 : i;
    }

    private static float[] hsv(int rgb) {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        int d = max - min;
        float h = d == 0 ? 0f : hue(r, g, b, max, d);
        float s = max == 0 ? 0f : d / (float) max;
        return new float[] {h, s, max / 255f};
    }

    private static float hue(int r, int g, int b, int max, int d) {
        float h;
        if (max == r) h = 60f * (((g - b) / (float) d) % 6f);
        else if (max == g) h = 60f * ((b - r) / (float) d + 2f);
        else h = 60f * ((r - g) / (float) d + 4f);
        return h < 0f ? h + 360f : h;
    }

    private static int hsvToRgb(float h, float s, float v) {
        float c = v * s;
        float hh = h / 60f;
        float x = c * (1f - Math.abs(hh % 2f - 1f));
        float m = v - c;
        float r, g, b;
        switch ((int) hh) {
            case 0:  r = c; g = x; b = 0; break;
            case 1:  r = x; g = c; b = 0; break;
            case 2:  r = 0; g = c; b = x; break;
            case 3:  r = 0; g = x; b = c; break;
            case 4:  r = x; g = 0; b = c; break;
            default: r = c; g = 0; b = x; break;
        }
        return (Math.round((r + m) * 255f) << 16)
             | (Math.round((g + m) * 255f) << 8)
             |  Math.round((b + m) * 255f);
    }

    /** Calls a no-argument method by name, caching it per class; never throws. */
    private static final class Probe {
        private final String name;
        private Class<?> cls;
        private Method method;

        Probe(String name) {
            this.name = name;
        }

        Object call(Object target) {
            if (target == null) return null;
            Class<?> k = target.getClass();
            if (k != cls) {
                cls = k;
                method = find(k);
            }
            if (method == null) return null;
            try {
                return method.invoke(target);
            } catch (Throwable t) {
                return null;
            }
        }

        private Method find(Class<?> k) {
            for (Class<?> c = k; c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (Throwable ignored) {
                    // keep looking up the hierarchy
                }
            }
            return null;
        }
    }
}
