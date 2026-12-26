# Preserve BloodView and VaultNative JNI entry points under R8 minification.
-keep class org.bloodlang.ui.BloodView { native <methods>; }
-keep class dev.sshvault.VaultNative { native <methods>; }

# Keep reflective BloodView construction and chrome helpers used by MainActivity.
-keep class org.bloodlang.ui.BloodView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, org.bloodlang.ui.BloodView$Blending);
    public void setDarkStatusBarIcons(boolean);
    public void requestFrame();
    public boolean postEvent(int, byte[]);
}
-keep class org.bloodlang.ui.BloodView$Blending { *; }
