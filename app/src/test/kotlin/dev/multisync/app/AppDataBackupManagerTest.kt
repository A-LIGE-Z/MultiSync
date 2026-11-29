package dev.multisync.app

import dev.multisync.core.AppRule
import dev.multisync.core.effectiveBackupPrivateData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppDataBackupManagerTest {
    @Test fun defaultAppRulePrivateDataTogglePropagatesReactively() {
        val app = RuntimeEnvironment.getApplication() as SyncApplication
        val rule = AppRule("r1", "一墨工具", "com.example.yimo", "多端同步/apps/一墨工具")
        assertFalse(rule.effectiveBackupPrivateData(app.settings.defaultAppRuleState.value))

        app.settings.saveDefaultAppRule(AppRule("default", "", "", "", backupPrivateData = true))
        assertTrue(rule.effectiveBackupPrivateData(app.settings.defaultAppRuleState.value))
        assertFalse(rule.copy(backupPrivateData = false).effectiveBackupPrivateData(app.settings.defaultAppRuleState.value))

        app.settings.saveDefaultAppRule(AppRule("default", "", "", "", backupPrivateData = false))
        assertFalse(rule.effectiveBackupPrivateData(app.settings.defaultAppRuleState.value))
        assertTrue(rule.copy(backupPrivateData = true).effectiveBackupPrivateData(app.settings.defaultAppRuleState.value))
    }
}
