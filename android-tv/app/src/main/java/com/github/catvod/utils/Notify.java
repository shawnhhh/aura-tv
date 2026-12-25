package com.github.catvod.utils;

import android.content.Context;

import com.github.catvod.Runtime;

/**
 * Host override for CatVod's plugin toast helper. Loaded parent-first by
 * DexClassLoader so arbitrary provider notifications (such as transient
 * mirror errors during successful playback) never display raw Android Toasts
 * over video playback and instead flow through Runtime.toast suppression.
 */
public final class Notify {
    private Notify() {}

    public static void show(String text) {
        Runtime.toast(text);
    }

    public static void show(CharSequence text) {
        Runtime.toast(text == null ? null : text.toString());
    }

    public static void show(int resId) {
        Runtime.toast(null);
    }

    public static void show(Context context, String text) {
        Runtime.toast(text);
    }

    public static void show(String text, int duration) {
        Runtime.toast(text);
    }

    public static void dismiss() {
        // Host owns playback chrome; plugin progress overlays are suppressed.
    }

    public static void progress(Context context) {
        // Host owns playback loading indicators; plugin progress dialogs are suppressed.
    }
}
