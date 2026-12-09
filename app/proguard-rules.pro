# Keep classes referenced from AndroidManifest and OpenGL / WallpaperService
-keep class com.liquidwallpaper.app.wallpaper.** { *; }

# Custom views inflated by name from XML layouts
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
