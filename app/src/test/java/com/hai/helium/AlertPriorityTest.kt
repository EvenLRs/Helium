package com.hai.helium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AlertPriorityTest {

    @Test
    fun integerPrioritiesOrderAllNineAlerts() {
        assertEquals(1, HomeAlert.UNCONFIRMED.priority)
        assertEquals(2, HomeAlert.APP_STATE_UNKNOWN.priority)
        assertEquals(3, HomeAlert.CANNOT_THAW.priority)
        assertEquals(4, HomeAlert.METHOD_UNAVAILABLE.priority)
        assertEquals(5, HomeAlert.DISCONNECTED.priority)
        assertEquals(6, HomeAlert.READ_FAILURE.priority)
        assertEquals(7, HomeAlert.SCOPE.priority)
        assertEquals(8, HomeAlert.INJECTION.priority)
        assertEquals(9, HomeAlert.AUTO_FREEZE_FAILED.priority)
        assertEquals(9, HomeAlert.entries.size)

        assertEquals(
            HomeAlert.DISCONNECTED,
            HomeStateReducer.selectHighestAlert(
                loading = false, unconfirmed = false, unknownCount = 0, cannotThawCount = 0,
                methodUnavailable = false, frameworkConnected = false, synced = false,
                systemScopeMissing = true, injectedEmpty = true,
            ),
        )
    }

    @Test
    fun externalImportEntryAndAlertAreCompletelyRemoved() {
        assertFalse(HomeAlert.entries.any { it.name == "EXTERNAL_IMPORT" })
        assertNull(
            HomeStateReducer.selectHighestAlert(
                loading = false,
                unconfirmed = false,
                unknownCount = 0,
                cannotThawCount = 0,
                methodUnavailable = false,
                frameworkConnected = true,
                synced = true,
                systemScopeMissing = false,
                injectedEmpty = false,
                autoFreezeFailedCount = 0,
            ),
        )
        assertFalse(HeliumState::class.java.declaredFields.any { it.name == "externalFrozenApps" })
        assertFalse(HeliumModel::class.java.declaredMethods.any {
            it.name == "scanExternalFrozen" || it.name == "importExternalFrozen"
        })
    }

    private fun alert(
        connecting: Boolean,
        unconfirmed: Boolean = false,
        unknownCount: Int = 0,
        cannotThawCount: Int = 0,
        methodUnavailable: Boolean = false,
        autoFreezeFailedCount: Int = 0,
    ) = HomeStateReducer.selectHighestAlert(
        loading = false, unconfirmed = unconfirmed, unknownCount = unknownCount,
        cannotThawCount = cannotThawCount, methodUnavailable = methodUnavailable,
        frameworkConnected = false, synced = false, systemScopeMissing = false, injectedEmpty = true,
        autoFreezeFailedCount = autoFreezeFailedCount, frameworkConnecting = connecting,
    )

    @Test
    fun connectingSuppressesOnlyConnectionDerivedAlerts() {
        assertNull(alert(connecting = true))
        assertEquals(HomeAlert.UNCONFIRMED, alert(connecting = true, unconfirmed = true))
        assertEquals(HomeAlert.APP_STATE_UNKNOWN, alert(connecting = true, unknownCount = 1))
        assertEquals(HomeAlert.CANNOT_THAW, alert(connecting = true, cannotThawCount = 1))
        assertEquals(HomeAlert.METHOD_UNAVAILABLE, alert(connecting = true, methodUnavailable = true))
        assertEquals(HomeAlert.AUTO_FREEZE_FAILED, alert(connecting = true, autoFreezeFailedCount = 1))
        assertEquals(HomeAlert.DISCONNECTED, alert(connecting = false))
    }
}
