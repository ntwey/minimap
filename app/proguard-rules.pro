# Room's KSP processor generates targeted consumer rules automatically; avoid blanket package keeps (T5).

# Strip verbose/debug/info Logcat statements in minified release builds so tile coordinates & paths
# are never written to system logs on user devices (fixes S4).
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
