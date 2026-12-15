# Logging hygiene (08 §10, 10 §4.9, T2.10): release builds drop Log.v and Log.d calls. Telemetry.debug
# goes to Log.d, so development detail never reaches a release logcat. Checked by checkNoAndroidLog.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
