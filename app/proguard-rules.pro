# 保留 Compose 运行时与协程相关（R8 有时会误删）
-keep class androidx.compose.runtime.** { *; }
-keepclassmembers class ** {
    @androidx.compose.runtime.Composable <methods>;
}
# 保留枚举序列化（State/JSON 用到反射的类）
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
