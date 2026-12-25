// Compile-time signatures only. LSPosed supplies these types at runtime.
package de.robv.android.xposed;
public final class XposedBridge {
    public static native XC_MethodHook.Unhook hookMethod(java.lang.reflect.Member method, XC_MethodHook callback);
    public static native void log(String message);
}
