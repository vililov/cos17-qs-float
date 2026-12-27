package de.robv.android.xposed;

import java.lang.reflect.Member;

/** Compile-time stub of the classic Xposed API (provided at runtime by LSPosed). */
public final class XposedBridge {

    private XposedBridge() {
    }

    public static void log(String text) {
    }

    public static void log(Throwable t) {
    }

    public static XC_MethodHook.Unhook hookMethod(Member method, XC_MethodHook callback) {
        return null;
    }
}
