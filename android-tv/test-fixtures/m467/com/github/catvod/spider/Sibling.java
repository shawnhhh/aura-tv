// Original HERRIN test-only provider in the same approved JAR as Fixture.
package com.github.catvod.spider;

import android.content.Context;
import com.github.catvod.crawler.Spider;

public final class Sibling extends Spider {
    @Override public void init(Context context, String extend) {
        if (!Init.initialized) throw new IllegalStateException("Missing shared runtime");
    }

    @Override public String searchContent(String keyword, boolean quick) {
        return "{\"list\":[{\"vod_id\":\"sibling\",\"vod_name\":\"Synthetic sibling\"}]}";
    }
}
