package tv.herrin.audit;

import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import com.android.uiautomator.core.UiObject;
import com.android.uiautomator.core.UiSelector;
import com.android.uiautomator.testrunner.UiAutomatorTestCase;

/** API 28 shell harness for Unicode titles. Never touches the clipboard or switches IMEs. */
public final class SearchTitle extends UiAutomatorTestCase {
    public void testTitle() {
        String title = getParams().getString("title");
        String pkg = getParams().getString("target");
        assertTrue("tv.herrin.app.vidda".equals(pkg) || "tv.herrin.app".equals(pkg));
        assertNotNull(title);
        assertTrue(title.length() > 0 && title.length() <= 100);
        new Field(pkg).fill(title);
    }

    static final class Field extends UiObject {
        Field(String pkg) {
            super(new UiSelector().packageName(pkg).resourceId("search-input"));
        }

        void fill(String text) {
            AccessibilityNodeInfo node = findAccessibilityNodeInfo(4000);
            assertNotNull(node);
            assertTrue(node.isEditable() && node.isFocused() && !node.isPassword());
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args));
        }
    }
}
