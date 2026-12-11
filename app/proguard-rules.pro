# Tối ưu tối đa kích thước APK và tốc độ khởi động với R8
-repackageclasses ''
-allowaccessmodification
-optimizationpasses 5

# Loại bỏ log debug trong bản release để giảm overhead runtime
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
