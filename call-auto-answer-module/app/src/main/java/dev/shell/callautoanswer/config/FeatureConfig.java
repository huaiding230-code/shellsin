package dev.shell.callautoanswer.config;

import io.github.libxposed.api.XposedModule;

/** Shared feature switches read once when each target package process starts. */
public final class FeatureConfig {
    public static final String PREFERENCES_GROUP = "module_features";
    public static final String AUTO_ANSWER = "auto_answer";
    public static final String CALL_LOG_EDIT = "call_log_edit";
    public static final String CALL_LOG_GEO = "call_log_geo";
    public static final String CALL_LOG_SPECIAL_NAME = "call_log_special_name";
    public static final String SMS_SPOOF = "sms_spoof";
    public static final String CALENDAR_LUNAR = "calendar_lunar";
    public static final String LAUNCHER_ICON_EDIT = "launcher_icon_edit";

    private FeatureConfig() {}

    /** Unconfigured switches default to enabled to preserve the current behavior. */
    public static boolean isEnabled(XposedModule module, String key) {
        try {
            return module.getRemotePreferences(PREFERENCES_GROUP).getBoolean(key, true);
        } catch (Throwable ignored) {
            return true;
        }
    }
}