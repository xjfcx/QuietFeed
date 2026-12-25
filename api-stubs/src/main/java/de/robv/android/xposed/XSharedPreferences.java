// Compile-time signatures only. LSPosed supplies these types at runtime.
package de.robv.android.xposed;
public final class XSharedPreferences {
    public XSharedPreferences(String pkg, String name) { throw new UnsupportedOperationException(); }
    public native void reload();
    public native String getString(String key, String fallback);
}
