// SPDX-License-Identifier: GPL-3.0-only
package com.github.catvod.spider;
import android.content.Context;
public final class Init {
    static String base;
    public static void init(Context context) throws Exception {
        base = (String) Class.forName("com.github.catvod.Proxy")
            .getMethod("getUrl", boolean.class).invoke(null, true);
    }
}
