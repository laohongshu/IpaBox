// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Persisted container runtime, GPU, and developer debugging bridge settings.
 */
public final class ContainerSettings {
    static final int DEV_BRIDGE_PORT = 8765;
    public static final int THEME_SYSTEM = 0;
    public static final int THEME_LIGHT = 1;
    public static final int THEME_DARK = 2;
    public static final int LANG_SYSTEM = 0;
    public static final int LANG_ZH = 1;
    public static final int LANG_EN = 2;
    public static final int GRID_COLUMNS_MIN = 3;
    public static final int GRID_COLUMNS_DEFAULT = 4;
    public static final int GRID_COLUMNS_MAX = 5;
    public static final int GPU_DRIVER_AUTO = 0;
    public static final int GPU_DRIVER_TURNIP = 1;
    public static final int GPU_DRIVER_SYSTEM = 2;
    public static final int GPU_DRIVER_PANVK = 3;
    public static final int TURNIP_SAFE = 0;
    public static final int TURNIP_UBWC_HINT = 1;
    public static final int TURNIP_UBWC = 2;
    public static final int TURNIP_SYSMEM = 3;
    public static final int REFRESH_AUTO = 0;
    public static final int REFRESH_60 = 60;
    public static final int REFRESH_30 = 30;
    public static final String DEVICE_MODEL_DEFAULT = "iPhone14,7";

    private static final String PREFS = "ipabox_settings";
    private static final String KEY_GPU = "gpu_enabled";
    private static final String KEY_GPU_DRIVER = "gpu_driver_mode";
    private static final String KEY_TURNIP_MODE = "turnip_mode";
    private static final String KEY_HZ = "high_refresh_enabled";
    private static final String KEY_REFRESH_MODE = "refresh_mode";
    private static final String KEY_DEVICE_MODEL = "device_model";
    private static final String KEY_DEVICE_MODEL_PAD = "device_model_pad";
    private static final String KEY_DISPLAY_POINTS = "display_points";
    private static final String KEY_DISPLAY_SCALE = "display_scale";
    private static final String KEY_DISPLAY_BOOT_SCALE = "display_boot_scale";
    private static final String KEY_PIXEL_PERFECT = "pixel_perfect";
    private static final String KEY_IMMERSIVE_DISPLAY = "immersive_display";
    private static final String KEY_PIP = "picture_in_picture";
    private static final String KEY_NAV_BAR = "keep_nav_bar";
    private static final String KEY_BOTTOM_ROOM = "bottom_gesture_room";
    private static final String KEY_RIGHT_EDGE_HOME = "right_edge_home";
    private static final String KEY_PIN_SCREEN = "pin_screen";
    private static final String KEY_CAMERA_PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final int DEFAULT_DOWNLOAD_CONNECTIONS = 6;
    static final String KEY_CUTOUT_STYLE = "cutout_style";
    static final int CUTOUT_OFF = 0;
    static final int CUTOUT_ISLAND = 1;
    static final int CUTOUT_NOTCH = 2;
    private static final String KEY_HW_VIDEO_DECODE = "hw_video_decode_enabled";
    private static final String KEY_CAMERA = "iphone_camera_enabled";
    private static final String KEY_BACKGROUND_AUDIO = "background_audio";
    private static final String KEY_CARPLAY = "carplay_enabled";
    private static final String KEY_SILEO = "sileo_enabled";
    private static final String KEY_TWEAKS = "tweaks_enabled";
    private static final String KEY_DEV_BRIDGE = "dev_bridge_enabled";
    private static final String KEY_DEV_LAN = "dev_bridge_lan";
    private static final String KEY_DEV_TOKEN = "dev_bridge_token";
    private static final String KEY_KEEP_ALIVE = "container_keep_alive";
    private static final String KEY_AUTO_PREWARM = "auto_prewarm";
    private static final String KEY_LITE_MODE = "container_lite_mode";
    private static final String KEY_BACK_BRIDGE = "android_back_bridge";
    private static final String KEY_SINGLE_APP_MODE = "fast_single_app_mode";
    private static final String KEY_FLOATING_BAR = "container_floating_bar";
    private static final String KEY_SHOW_SYSTEM_TOOLS = "show_system_tools";
    private static final String KEY_THEME_MODE = "theme_mode";
    private static final String KEY_APP_LANGUAGE = "app_language";
    private static final String KEY_LAUNCHER_COLUMNS = "launcher_grid_columns";
    private static final String KEY_HIDE_APP_LABELS = "launcher_hide_app_labels";
    private static final String KEY_HIDDEN_APPS = "launcher_hidden_apps";
    private static final String KEY_PINNED_APPS = "launcher_pinned_apps";
    private static final String KEY_UNPINNED_USER_APPS = "launcher_unpinned_user_apps";

    private ContainerSettings() { }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isGpuEnabled(Context c) {
        return prefs(c).getBoolean(KEY_GPU, true);
    }

    static void setGpuEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_GPU, enabled).apply();
    }

    static int getGpuDriverMode(Context c) {
        int mode = prefs(c).getInt(KEY_GPU_DRIVER, GPU_DRIVER_AUTO);
        if (mode < GPU_DRIVER_AUTO || mode > GPU_DRIVER_PANVK) return GPU_DRIVER_AUTO;
        return mode;
    }

    static void setGpuDriverMode(Context c, int mode) {
        int safe = (mode >= GPU_DRIVER_AUTO && mode <= GPU_DRIVER_PANVK) ? mode : GPU_DRIVER_AUTO;
        prefs(c).edit().putInt(KEY_GPU_DRIVER, safe).apply();
    }

    static String gpuDriverModeName(Context c) {
        int mode = getGpuDriverMode(c);
        if (mode == GPU_DRIVER_TURNIP) return "turnip";
        if (mode == GPU_DRIVER_PANVK) return "panvk";
        if (mode == GPU_DRIVER_SYSTEM) return "system";
        return "auto";
    }

    static boolean isHighRefreshEnabled(Context c) {
        return getRefreshMode(c) == REFRESH_AUTO;
    }

    static void setHighRefreshEnabled(Context c, boolean enabled) {
        setRefreshMode(c, enabled ? REFRESH_AUTO : REFRESH_60);
    }

    static int getTurnipMode(Context c) {
        int mode = prefs(c).getInt(KEY_TURNIP_MODE, TURNIP_SAFE);
        if (mode < TURNIP_SAFE || mode > TURNIP_SYSMEM) return TURNIP_SAFE;
        return mode;
    }

    static void setTurnipMode(Context c, int mode) {
        int safe = (mode >= TURNIP_SAFE && mode <= TURNIP_SYSMEM) ? mode : TURNIP_SAFE;
        prefs(c).edit().putInt(KEY_TURNIP_MODE, safe).apply();
    }

    static String turnipModeName(Context c) {
        switch (getTurnipMode(c)) {
            case TURNIP_UBWC_HINT: return "ubwc_hint";
            case TURNIP_UBWC: return "ubwc";
            case TURNIP_SYSMEM: return "sysmem";
            default: return "safe";
        }
    }

    static String[] turnipEnvArgs(Context c) {
        switch (getTurnipMode(c)) {
            case TURNIP_UBWC_HINT:
                return new String[] {"TU_DEBUG=", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1"};
            case TURNIP_UBWC:
                return new String[] {"TU_DEBUG="};
            case TURNIP_SYSMEM:
                return new String[] {"TU_DEBUG=sysmem,noubwc"};
            default:
                return new String[] {"TU_DEBUG=noubwc"};
        }
    }

    static int getRefreshMode(Context c) {
        SharedPreferences p = prefs(c);
        if (p.contains(KEY_REFRESH_MODE)) {
            int mode = p.getInt(KEY_REFRESH_MODE, REFRESH_AUTO);
            if (mode == REFRESH_AUTO || mode == REFRESH_60 || mode == REFRESH_30) return mode;
            return REFRESH_AUTO;
        }
        return p.getBoolean(KEY_HZ, true) ? REFRESH_AUTO : REFRESH_60;
    }

    static void setRefreshMode(Context c, int mode) {
        int safe = (mode == REFRESH_60 || mode == REFRESH_30) ? mode : REFRESH_AUTO;
        prefs(c).edit()
                .putInt(KEY_REFRESH_MODE, safe)
                .putBoolean(KEY_HZ, safe == REFRESH_AUTO)
                .apply();
    }

    static String refreshModeName(Context c) {
        int mode = getRefreshMode(c);
        if (mode == REFRESH_60) return "60Hz";
        if (mode == REFRESH_30) return "30Hz";
        return "auto";
    }

    static int getDisplayPoints(Context c) {
        int points = prefs(c).getInt(KEY_DISPLAY_POINTS, 390);
        if (points == PhoneDisplay.IPHONE_14) return points;
        for (int w : PhoneDisplay.WIDTHS) {
            if (w == points) return points;
        }
        return 390;
    }

    static void setDisplayPoints(Context c, int points) {
        int valid = 390;
        if (points == PhoneDisplay.IPHONE_14) {
            valid = PhoneDisplay.IPHONE_14;
        } else {
            for (int w : PhoneDisplay.WIDTHS) {
                if (w == points) {
                    valid = w;
                    break;
                }
            }
        }
        prefs(c).edit().putInt(KEY_DISPLAY_POINTS, valid).apply();
    }

    static int getDisplayScale(Context c) {
        int scale = prefs(c).getInt(KEY_DISPLAY_SCALE, 3);
        if (scale == PhoneDisplay.AUTO || scale == 2 || scale == 3) return scale;
        return 3;
    }

    static void setDisplayScale(Context c, int scale) {
        int valid = (scale == PhoneDisplay.AUTO || scale == 2) ? scale : 3;
        prefs(c).edit().putInt(KEY_DISPLAY_SCALE, valid).apply();
    }

    static int getDisplayBootScale(Context c) {
        return prefs(c).getInt(KEY_DISPLAY_BOOT_SCALE, 0);
    }

    static void setDisplayBootScale(Context c, int scale) {
        prefs(c).edit().putInt(KEY_DISPLAY_BOOT_SCALE, scale).commit();
    }

    static boolean isPixelPerfectEnabled(Context c) {
        return prefs(c).getBoolean(KEY_PIXEL_PERFECT, false);
    }

    static void setPixelPerfectEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_PIXEL_PERFECT, enabled).apply();
    }

    static boolean isImmersiveDisplayEnabled(Context c) {
        return prefs(c).getBoolean(KEY_IMMERSIVE_DISPLAY, false);
    }

    static void setImmersiveDisplayEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_IMMERSIVE_DISPLAY, enabled).apply();
    }

    static int getCutoutStyle(Context c) {
        int style = prefs(c).getInt(KEY_CUTOUT_STYLE, CUTOUT_ISLAND);
        if (style == CUTOUT_OFF || style == CUTOUT_ISLAND || style == CUTOUT_NOTCH) return style;
        return CUTOUT_ISLAND;
    }

    static void setCutoutStyle(Context c, int style) {
        int valid = (style == CUTOUT_OFF || style == CUTOUT_NOTCH) ? style : CUTOUT_ISLAND;
        prefs(c).edit().putInt(KEY_CUTOUT_STYLE, valid).apply();
        java.io.File root = new java.io.File(Kernel.home(c), "root");
        if (new java.io.File(root, "private/var/idroid").isDirectory()) {
            FastAppMode.syncSafeAreaConfig(c, root);
        }
    }

    static boolean isDisableBackdropCompute(Context c) {
        return true;
    }

    static boolean isHwVideoDecodeEnabled(Context c) {
        return prefs(c).getBoolean(KEY_HW_VIDEO_DECODE, false);
    }

    static void setHwVideoDecodeEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_HW_VIDEO_DECODE, enabled).apply();
    }

    static boolean isCameraEnabled(Context c) {
        return prefs(c).getBoolean(KEY_CAMERA, true);
    }

    static void setCameraEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_CAMERA, enabled).apply();
    }

    static boolean isBackgroundAudioEnabled(Context c) {
        return prefs(c).getBoolean(KEY_BACKGROUND_AUDIO, true);
    }

    static void setBackgroundAudioEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_BACKGROUND_AUDIO, enabled).apply();
    }

    static boolean isCarPlayEnabled(Context c) {
        return android.os.Build.VERSION.SDK_INT >= 36 && prefs(c).getBoolean(KEY_CARPLAY, false);
    }

    static void setCarPlayEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_CARPLAY, enabled).apply();
    }

    static boolean isSileoEnabled(Context c) {
        return prefs(c).getBoolean(KEY_SILEO, false);
    }

    static void setSileoEnabled(Context c, boolean enabled) {
        android.content.SharedPreferences.Editor editor = prefs(c).edit().putBoolean(KEY_SILEO, enabled);
        if (!enabled) {
            editor.putBoolean(KEY_TWEAKS, false);
        }
        editor.apply();
    }

    static boolean isTweaksEnabled(Context c) {
        return isSileoEnabled(c) && prefs(c).getBoolean(KEY_TWEAKS, false);
    }

    static void setTweaksEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_TWEAKS, enabled && isSileoEnabled(c)).apply();
    }

    static boolean isDevBridgeEnabled(Context c) {
        return prefs(c).getBoolean(KEY_DEV_BRIDGE, false);
    }

    static void setDevBridgeEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_DEV_BRIDGE, enabled).apply();
    }

    static boolean isDevBridgeLanAllowed(Context c) {
        return prefs(c).getBoolean(KEY_DEV_LAN, false);
    }

    static void setDevBridgeLanAllowed(Context c, boolean allowed) {
        prefs(c).edit().putBoolean(KEY_DEV_LAN, allowed).apply();
    }

    static boolean isKeepAliveEnabled(Context c) {
        return prefs(c).getBoolean(KEY_KEEP_ALIVE, true);
    }

    static void setKeepAliveEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply();
    }

    static boolean isAutoPrewarmEnabled(Context c) {
        return prefs(c).getBoolean(KEY_AUTO_PREWARM, true);
    }

    static void setAutoPrewarmEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_AUTO_PREWARM, enabled).apply();
    }

    static boolean isLiteModeEnabled(Context c) {
        SharedPreferences p = prefs(c);
        return p.getBoolean(KEY_LITE_MODE, false) || p.getBoolean(KEY_SINGLE_APP_MODE, false);
    }

    static void setLiteModeEnabled(Context c, boolean enabled) {
        prefs(c).edit()
                .putBoolean(KEY_LITE_MODE, enabled)
                .remove(KEY_SINGLE_APP_MODE)
                .apply();
    }

    static boolean isBackBridgeEnabled(Context c) {
        return prefs(c).getBoolean(KEY_BACK_BRIDGE, true);
    }

    static void setBackBridgeEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_BACK_BRIDGE, enabled).apply();
    }

    static boolean isSingleAppModeEnabled(Context c) {
        return FastAppMode.isConfigured(c);
    }

    static boolean isFloatingBarEnabled(Context c) {
        return prefs(c).getBoolean(KEY_FLOATING_BAR, true);
    }

    static void setFloatingBarEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_FLOATING_BAR, enabled).apply();
    }

    static boolean isShowSystemToolsEnabled(Context c) {
        return prefs(c).getBoolean(KEY_SHOW_SYSTEM_TOOLS, true);
    }

    static void setShowSystemToolsEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_SHOW_SYSTEM_TOOLS, enabled).apply();
    }

    public static int getThemeMode(Context c) {
        int mode = prefs(c).getInt(KEY_THEME_MODE, THEME_SYSTEM);
        return (mode == THEME_LIGHT || mode == THEME_DARK) ? mode : THEME_SYSTEM;
    }

    public static void setThemeMode(Context c, int mode) {
        int clean = (mode == THEME_LIGHT || mode == THEME_DARK) ? mode : THEME_SYSTEM;
        prefs(c).edit().putInt(KEY_THEME_MODE, clean).apply();
    }

    public static int getAppLanguage(Context c) {
        int mode = prefs(c).getInt(KEY_APP_LANGUAGE, LANG_SYSTEM);
        return (mode == LANG_ZH || mode == LANG_EN) ? mode : LANG_SYSTEM;
    }

    public static void setAppLanguage(Context c, int mode) {
        int clean = (mode == LANG_ZH || mode == LANG_EN) ? mode : LANG_SYSTEM;
        prefs(c).edit().putInt(KEY_APP_LANGUAGE, clean).apply();
    }

    public static int getLauncherGridColumns(Context c) {
        int cols = prefs(c).getInt(KEY_LAUNCHER_COLUMNS, GRID_COLUMNS_DEFAULT);
        if (cols < GRID_COLUMNS_MIN || cols > GRID_COLUMNS_MAX) return GRID_COLUMNS_DEFAULT;
        return cols;
    }

    public static void setLauncherGridColumns(Context c, int columns) {
        int clean = Math.max(GRID_COLUMNS_MIN, Math.min(GRID_COLUMNS_MAX, columns));
        prefs(c).edit().putInt(KEY_LAUNCHER_COLUMNS, clean).apply();
    }

    public static boolean isHideAppLabelsEnabled(Context c) {
        return prefs(c).getBoolean(KEY_HIDE_APP_LABELS, false);
    }

    public static void setHideAppLabelsEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_HIDE_APP_LABELS, enabled).apply();
    }

    public static Set<String> getHiddenApps(Context c) {
        Set<String> raw = prefs(c).getStringSet(KEY_HIDDEN_APPS, null);
        return raw == null ? new HashSet<>() : new HashSet<>(raw);
    }

    public static void setAppHidden(Context c, String bundleId, boolean hidden) {
        if (bundleId == null || bundleId.isEmpty()) return;
        Set<String> next = getHiddenApps(c);
        if (hidden) next.add(bundleId);
        else next.remove(bundleId);
        prefs(c).edit().putStringSet(KEY_HIDDEN_APPS, next).apply();
    }

    public static void clearHiddenApps(Context c) {
        prefs(c).edit().remove(KEY_HIDDEN_APPS).apply();
    }

    static Set<String> getPinnedApps(Context c) {
        Set<String> raw = prefs(c).getStringSet(KEY_PINNED_APPS, null);
        return raw == null ? new HashSet<>() : new HashSet<>(raw);
    }

    static Set<String> getUnpinnedUserApps(Context c) {
        Set<String> raw = prefs(c).getStringSet(KEY_UNPINNED_USER_APPS, null);
        return raw == null ? new HashSet<>() : new HashSet<>(raw);
    }

    static boolean isPinnedToTop(Context c, String bundleId, boolean isSystem) {
        if (bundleId == null || bundleId.isEmpty()) return false;
        return isSystem
                ? getPinnedApps(c).contains(bundleId)
                : !getUnpinnedUserApps(c).contains(bundleId);
    }

    static void setPinnedToTop(Context c, String bundleId, boolean isSystem, boolean pinned) {
        if (bundleId == null || bundleId.isEmpty()) return;
        if (isSystem) {
            Set<String> next = getPinnedApps(c);
            if (pinned) next.add(bundleId);
            else next.remove(bundleId);
            prefs(c).edit().putStringSet(KEY_PINNED_APPS, next).apply();
        } else {
            Set<String> next = getUnpinnedUserApps(c);
            if (pinned) next.remove(bundleId);
            else next.add(bundleId);
            prefs(c).edit().putStringSet(KEY_UNPINNED_USER_APPS, next).apply();
        }
    }

    static void removeAppPinState(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return;
        Set<String> pinned = getPinnedApps(c);
        Set<String> unpinned = getUnpinnedUserApps(c);
        Set<String> hidden = getHiddenApps(c);
        boolean changedPinned = pinned.remove(bundleId);
        boolean changedUnpinned = unpinned.remove(bundleId);
        boolean changedHidden = hidden.remove(bundleId);
        if (!changedPinned && !changedUnpinned && !changedHidden) return;
        SharedPreferences.Editor editor = prefs(c).edit();
        if (changedPinned) editor.putStringSet(KEY_PINNED_APPS, pinned);
        if (changedUnpinned) editor.putStringSet(KEY_UNPINNED_USER_APPS, unpinned);
        if (changedHidden) editor.putStringSet(KEY_HIDDEN_APPS, hidden);
        editor.apply();
    }

    static synchronized String getDevBridgeToken(Context c) {
        String existing = prefs(c).getString(KEY_DEV_TOKEN, null);
        if (existing != null && existing.length() == 16) return existing;
        return regenerateDevBridgeToken(c);
    }

    static synchronized String regenerateDevBridgeToken(Context c) {
        byte[] raw = new byte[8];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        String token = sb.toString();
        prefs(c).edit().putString(KEY_DEV_TOKEN, token).apply();
        return token;
    }

    public static String normalizeDeviceModel(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        String prefix;
        if (lower.startsWith("iphone")) {
            prefix = "iPhone";
        } else if (lower.startsWith("ipad")) {
            prefix = "iPad";
        } else if (lower.startsWith("ipod")) {
            prefix = "iPod";
        } else {
            return null;
        }
        String rest = s.substring(prefix.length());
        int comma = rest.indexOf(',');
        if (comma <= 0 || comma == rest.length() - 1) return null;
        String majorStr = rest.substring(0, comma);
        String minorStr = rest.substring(comma + 1);
        if (majorStr.length() > 2 || minorStr.length() > 2) return null;
        for (int i = 0; i < majorStr.length(); i++) {
            if (!Character.isDigit(majorStr.charAt(i))) return null;
        }
        for (int i = 0; i < minorStr.length(); i++) {
            if (!Character.isDigit(minorStr.charAt(i))) return null;
        }
        int major = Integer.parseInt(majorStr);
        int minor = Integer.parseInt(minorStr);
        if (major < 1 || minor < 1) return null;
        if (!majorStr.equals(Integer.toString(major)) || !minorStr.equals(Integer.toString(minor))) return null;
        return prefix + major + "," + minor;
    }

    public static String defaultDeviceModel(Context c) {
        return ContainerDevice.current(c).model;
    }

    private static String deviceModelKey(Context c) {
        return ContainerDevice.current(c).isPad() ? KEY_DEVICE_MODEL_PAD : KEY_DEVICE_MODEL;
    }

    public static String getDeviceModel(Context c) {
        String def = defaultDeviceModel(c);
        String norm = normalizeDeviceModel(prefs(c).getString(deviceModelKey(c), def));
        return norm != null ? norm : def;
    }

    public static void setDeviceModel(Context c, String model) {
        String def = defaultDeviceModel(c);
        String norm = normalizeDeviceModel(model);
        prefs(c).edit().putString(deviceModelKey(c), norm != null ? norm : def).apply();
    }

    public static boolean isPipEnabled(Context c) {
        return prefs(c).getBoolean(KEY_PIP, false);
    }

    public static void setPipEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_PIP, enabled).apply();
    }

    public static boolean isKeepNavBarEnabled(Context c) {
        return prefs(c).getBoolean(KEY_NAV_BAR, false);
    }

    public static void setKeepNavBarEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_NAV_BAR, enabled).apply();
    }

    public static boolean isBottomRoomEnabled(Context c) {
        return prefs(c).getBoolean(KEY_BOTTOM_ROOM, false);
    }

    public static void setBottomRoomEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_BOTTOM_ROOM, enabled).apply();
    }

    public static boolean isRightEdgeHomeEnabled(Context c) {
        return prefs(c).getBoolean(KEY_RIGHT_EDGE_HOME, false);
    }

    public static void setRightEdgeHomeEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_RIGHT_EDGE_HOME, enabled).apply();
    }

    public static boolean isPinScreenEnabled(Context c) {
        return prefs(c).getBoolean(KEY_PIN_SCREEN, false);
    }

    public static void setPinScreenEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_PIN_SCREEN, enabled).apply();
    }

    public static boolean isCameraPreferWideEnabled(Context c) {
        return prefs(c).getBoolean(KEY_CAMERA_PREFER_WIDE, false);
    }

    public static void setCameraPreferWideEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_CAMERA_PREFER_WIDE, enabled).apply();
    }

    static int clampDownloadConnections(int count) {
        return Math.max(1, Math.min(12, count));
    }

    public static int getDownloadConnections(Context c) {
        return DEFAULT_DOWNLOAD_CONNECTIONS;
    }

    public static String deviceModelDisplayName(String model) {
        if (model == null) return "iPhone 14";
        switch (model) {
            case "iPhone1,1": return "iPhone";
            case "iPhone1,2": return "iPhone 3G";
            case "iPhone2,1": return "iPhone 3GS";
            case "iPhone3,1":
            case "iPhone3,2":
            case "iPhone3,3": return "iPhone 4";
            case "iPhone4,1":
            case "iPhone4,2":
            case "iPhone4,3": return "iPhone 4S";
            case "iPhone5,1":
            case "iPhone5,2": return "iPhone 5";
            case "iPhone5,3":
            case "iPhone5,4": return "iPhone 5C";
            case "iPhone6,1":
            case "iPhone6,2": return "iPhone 5S";
            case "iPhone7,2": return "iPhone 6";
            case "iPhone7,1": return "iPhone 6 Plus";
            case "iPhone8,1": return "iPhone 6S";
            case "iPhone8,2": return "iPhone 6S Plus";
            case "iPhone8,4": return "iPhone SE";
            case "iPhone9,1":
            case "iPhone9,3": return "iPhone 7";
            case "iPhone9,2":
            case "iPhone9,4": return "iPhone 7 Plus";
            case "iPhone10,1":
            case "iPhone10,4": return "iPhone 8";
            case "iPhone10,2":
            case "iPhone10,5": return "iPhone 8 Plus";
            case "iPhone10,3":
            case "iPhone10,6": return "iPhone X";
            case "iPhone11,2": return "iPhone XS";
            case "iPhone11,4":
            case "iPhone11,6": return "iPhone XS Max";
            case "iPhone11,8": return "iPhone XR";
            case "iPhone12,1": return "iPhone 11";
            case "iPhone12,3": return "iPhone 11 Pro";
            case "iPhone12,5": return "iPhone 11 Pro Max";
            case "iPhone12,8": return "iPhone SE 2";
            case "iPhone13,1": return "iPhone 12 mini";
            case "iPhone13,2": return "iPhone 12";
            case "iPhone13,3": return "iPhone 12 Pro";
            case "iPhone13,4": return "iPhone 12 Pro Max";
            case "iPhone14,4": return "iPhone 13 mini";
            case "iPhone14,5": return "iPhone 13";
            case "iPhone14,2": return "iPhone 13 Pro";
            case "iPhone14,3": return "iPhone 13 Pro Max";
            case "iPhone14,6": return "iPhone SE 3";
            case "iPhone14,7": return "iPhone 14";
            case "iPhone14,8": return "iPhone 14 Plus";
            case "iPhone15,2": return "iPhone 14 Pro";
            case "iPhone15,3": return "iPhone 14 Pro Max";
            case "iPhone15,4": return "iPhone 15";
            case "iPhone15,5": return "iPhone 15 Plus";
            case "iPhone16,1": return "iPhone 15 Pro";
            case "iPhone16,2": return "iPhone 15 Pro Max";
            case "iPhone17,3": return "iPhone 16";
            case "iPhone17,4": return "iPhone 16 Plus";
            case "iPhone17,1": return "iPhone 16 Pro";
            case "iPhone17,2": return "iPhone 16 Pro Max";
            case "iPhone17,5": return "iPhone 16e";
            case "iPhone18,1": return "iPhone 17 Pro";
            case "iPhone18,2": return "iPhone 17 Pro Max";
            case "iPhone18,3": return "iPhone 17";
            case "iPhone18,4": return "iPhone Air";
            case "iPhone18,5": return "iPhone 17e";
            case "iPhone19,2": return "iPhone 18 Pro";
            case "iPhone19,3":
            case "iPhone19,7": return "iPhone 18 Pro Max";
            case "iPhone19,4": return "iPhone Duo";
            case "iPad1,1": return "iPad";
            case "iPad2,1":
            case "iPad2,2":
            case "iPad2,3":
            case "iPad2,4": return "iPad 2";
            case "iPad3,1":
            case "iPad3,2":
            case "iPad3,3": return "iPad 3";
            case "iPad3,4":
            case "iPad3,5":
            case "iPad3,6": return "iPad 4";
            case "iPad6,11":
            case "iPad6,12": return "iPad 5";
            case "iPad7,5":
            case "iPad7,6": return "iPad 6";
            case "iPad7,11":
            case "iPad7,12": return "iPad 7";
            case "iPad11,6":
            case "iPad11,7": return "iPad 8";
            case "iPad12,1":
            case "iPad12,2": return "iPad 9";
            case "iPad13,18":
            case "iPad13,19": return "iPad 10";
            case "iPad15,7":
            case "iPad15,8": return "iPad (A16)";
            case "iPad4,1":
            case "iPad4,2":
            case "iPad4,3": return "iPad Air";
            case "iPad5,3":
            case "iPad5,4": return "iPad Air 2";
            case "iPad11,3":
            case "iPad11,4": return "iPad Air 3";
            case "iPad13,1":
            case "iPad13,2": return "iPad Air 4";
            case "iPad13,16":
            case "iPad13,17": return "iPad Air 5";
            case "iPad14,8":
            case "iPad14,9": return "iPad Air 11-inch (M2)";
            case "iPad15,3":
            case "iPad15,4": return "iPad Air 11-inch (M3)";
            case "iPad16,8":
            case "iPad16,9": return "iPad Air 11-inch (M4)";
            case "iPad14,10":
            case "iPad14,11": return "iPad Air 13-inch (M2)";
            case "iPad15,5":
            case "iPad15,6": return "iPad Air 13-inch (M3)";
            case "iPad16,10":
            case "iPad16,11": return "iPad Air 13-inch (M4)";
            case "iPad2,5":
            case "iPad2,6":
            case "iPad2,7": return "iPad Mini";
            case "iPad4,4":
            case "iPad4,5":
            case "iPad4,6": return "iPad Mini 2";
            case "iPad4,7":
            case "iPad4,8":
            case "iPad4,9": return "iPad Mini 3";
            case "iPad5,1":
            case "iPad5,2": return "iPad Mini 4";
            case "iPad11,1":
            case "iPad11,2": return "iPad Mini 5";
            case "iPad14,1":
            case "iPad14,2": return "iPad Mini 6";
            case "iPad16,1":
            case "iPad16,2": return "iPad Mini 7 (A17 Pro)";
            case "iPad19,1":
            case "iPad19,2": return "iPad Mini 8 (A20 Pro)";
            case "iPad6,3":
            case "iPad6,4": return "iPad Pro 9.7-inch";
            case "iPad7,3":
            case "iPad7,4": return "iPad Pro 10.5-inch";
            case "iPad8,1":
            case "iPad8,2":
            case "iPad8,3":
            case "iPad8,4": return "iPad Pro 11-inch";
            case "iPad8,9":
            case "iPad8,10": return "iPad Pro 11-inch 2";
            case "iPad13,4":
            case "iPad13,5":
            case "iPad13,6":
            case "iPad13,7": return "iPad Pro 11-inch 3";
            case "iPad14,3":
            case "iPad14,4": return "iPad Pro 11-inch (M2)";
            case "iPad16,3":
            case "iPad16,4": return "iPad Pro 11-inch (M4)";
            case "iPad17,1":
            case "iPad17,2": return "iPad Pro 11-inch (M5)";
            case "iPad6,7":
            case "iPad6,8": return "iPad Pro 12.9-inch";
            case "iPad7,1":
            case "iPad7,2": return "iPad Pro 12.9-inch 2";
            case "iPad8,5":
            case "iPad8,6":
            case "iPad8,7":
            case "iPad8,8": return "iPad Pro 12.9-inch 3";
            case "iPad8,11":
            case "iPad8,12": return "iPad Pro 12.9-inch 4";
            case "iPad13,8":
            case "iPad13,9":
            case "iPad13,10":
            case "iPad13,11": return "iPad Pro 12.9-inch 5";
            case "iPad14,5":
            case "iPad14,6": return "iPad Pro 12.9-inch (M2)";
            case "iPad16,5":
            case "iPad16,6": return "iPad Pro 13-inch (M4)";
            case "iPad17,3":
            case "iPad17,4": return "iPad Pro 13-inch (M5)";
            case "iPod1,1": return "iPod Touch";
            case "iPod2,1": return "iPod Touch 2";
            case "iPod3,1": return "iPod Touch 3";
            case "iPod4,1": return "iPod Touch 4";
            case "iPod5,1": return "iPod Touch 5";
            case "iPod7,1": return "iPod Touch 6";
            case "iPod9,1": return "iPod Touch 7";
            default: return model;
        }
    }

    static boolean isRebuildIconsRequested(Context c, String model) {
        return prefs(c).getBoolean(IconCache.REBUILD + model, false);
    }

    static void setRebuildIconsRequested(Context c, String model, boolean requested) {
        prefs(c).edit().putBoolean(IconCache.REBUILD + model, requested).apply();
    }

    static boolean clearRebuildIconsRequested(Context c, String model) {
        return prefs(c).edit().remove(IconCache.REBUILD + model).commit();
    }
}
