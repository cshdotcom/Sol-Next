// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileDockPermissionTest {
    @Test fun grantInSettingsCanRestoreTheBackgroundShortcutWithoutAnAppTransition() {
        val dock = DockVisibility()
        dock.update(inApp = false, preference = true)
        dock.hideInApp()
        assertTrue(dock.restoreBackgroundShortcut(false, true, attached = false, locked = false))
        assertTrue(dock.enabled)
        assertFalse(dock.foreground)
        assertFalse(dock.showInApp)
        assertFalse(dock.restoreBackgroundShortcut(false, true, attached = true, locked = false))
    }

    @Test fun permissionIsNotAnOptInAndDoesNotOverrideLockOrForeground() {
        val dock = DockVisibility()
        assertFalse(dock.restoreBackgroundShortcut(false, false, attached = false, locked = false))
        assertFalse(dock.restoreBackgroundShortcut(false, true, attached = false, locked = true))
        assertFalse(dock.restoreBackgroundShortcut(true, true, attached = false, locked = false))
        assertFalse(dock.enabled)
        assertFalse(dock.showInApp)
    }

    @Test fun aLatePermissionCallbackPreservesAnExplicitlyOpenedPanel() {
        val dock = DockVisibility()
        dock.open(inApp = true)
        assertFalse(dock.restoreBackgroundShortcut(false, true, attached = true, locked = false))
        assertTrue(dock.showInApp)
        assertTrue(dock.foreground)
        assertTrue(dock.enabled)
    }
}
