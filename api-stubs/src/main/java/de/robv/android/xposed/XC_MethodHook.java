// Compile-time signatures only. LSPosed supplies these types at runtime.
package de.robv.android.xposed;
public abstract class XC_MethodHook {
    public static final class MethodHookParam { public Object thisObject; }
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}
    public class Unhook {}
}
