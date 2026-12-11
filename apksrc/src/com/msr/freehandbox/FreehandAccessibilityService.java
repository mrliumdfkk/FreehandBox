package com.msr.freehandbox;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

/**
 * Freehand's accessibility service.
 *
 * This service exists so the user <em>can</em> grant Freehand accessibility at
 * all -- without a declared AccessibilityService, the system's accessibility
 * settings offer nothing to switch on. In this version it is a deliberately
 * inert shell:
 *
 * <ul>
 *   <li>It registers for no events (accessibilityEventTypes="none").</li>
 *   <li>It cannot retrieve window content (canRetrieveWindowContent="false").</li>
 *   <li>onAccessibilityEvent and onInterrupt are empty -- no screen reading, no
 *       auto-clicking, no global actions, no data collection.</li>
 * </ul>
 *
 * The user must enable it manually in Android's accessibility settings; the
 * privilege status page only detects that state and deep-links to the toggle.
 * Nothing here grants or silently enables accessibility.
 */
public class FreehandAccessibilityService extends AccessibilityService {
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentionally empty: this build performs no accessibility work.
    }

    @Override
    public void onInterrupt() {
        // Intentionally empty: this build performs no accessibility work.
    }
}
