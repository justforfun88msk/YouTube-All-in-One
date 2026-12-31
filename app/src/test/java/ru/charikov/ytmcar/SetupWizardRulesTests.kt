package ru.charikov.ytmcar

import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.ui.SetupWizardRules

class SetupWizardRulesTests {
    @Test fun persistedStepIsBounded() {
        assertEquals(1, SetupWizardRules.normalizeStep(0))
        assertEquals(4, SetupWizardRules.normalizeStep(99))
        for (step in 1..4) assertEquals(step, SetupWizardRules.normalizeStep(step))
    }

    @Test fun anyStableReachableRouteCanContinue() {
        for (route in SetupWizardRules.Route.entries) {
            val snapshot = SetupWizardRules.NetworkSnapshot(route, 1L, null)
            assertTrue(SetupWizardRules.canProceedNetwork(snapshot, snapshot, true, false))
        }
    }

    @Test fun missingFailureOrStaleProbeCannotClaimSuccess() {
        val direct = SetupWizardRules.NetworkSnapshot(SetupWizardRules.Route.DIRECT, 1L, null)
        val proxy = SetupWizardRules.NetworkSnapshot(SetupWizardRules.Route.BUILTIN_VPN, 1L, 1L)
        assertFalse(SetupWizardRules.canProceedNetwork(null, direct, true, false))
        assertFalse(SetupWizardRules.canProceedNetwork(direct, direct, false, false))
        assertFalse(SetupWizardRules.canProceedNetwork(proxy, direct, true, false))
        assertFalse(SetupWizardRules.canProceedNetwork(direct, direct, true, true))
        assertFalse(SetupWizardRules.canProceedNetwork(direct, direct.copy(networkHandle = 2L), true, false))
        assertFalse(SetupWizardRules.canProceedNetwork(proxy, proxy.copy(engineGeneration = 2L), true, false))
    }
}
