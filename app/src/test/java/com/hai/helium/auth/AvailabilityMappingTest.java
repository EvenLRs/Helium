package com.hai.helium.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.biometric.BiometricManager;

import org.junit.Test;

public class AvailabilityMappingTest {

    @Test
    public void mapsStrongAndWeakCombinationsPerT09() {
        assertEquals(BiometricAvailability.AVAILABLE,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_SUCCESS, BiometricManager.BIOMETRIC_SUCCESS));

        assertEquals(BiometricAvailability.WEAK_ONLY,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED, BiometricManager.BIOMETRIC_SUCCESS));
        assertEquals(BiometricAvailability.WEAK_ONLY,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, BiometricManager.BIOMETRIC_SUCCESS));

        assertEquals(BiometricAvailability.NONE_ENROLLED,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED, BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED));
        assertEquals(BiometricAvailability.NO_HARDWARE,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE));

        // T09: Transient / unsupported STRONG must NOT be mapped to WEAK_ONLY even if WEAK succeeds
        assertEquals(BiometricAvailability.TEMP_UNAVAILABLE,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE, BiometricManager.BIOMETRIC_SUCCESS));
        assertEquals(BiometricAvailability.SECURITY_UPDATE_REQUIRED,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED, BiometricManager.BIOMETRIC_SUCCESS));
        assertEquals(BiometricAvailability.UNSUPPORTED,
                BiometricAvailability.map(BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED, BiometricManager.BIOMETRIC_SUCCESS));

        assertTrue(BiometricAvailability.WEAK_ONLY.isConfirmedPermanentlyLost());
        assertFalse(BiometricAvailability.TEMP_UNAVAILABLE.isConfirmedPermanentlyLost());
        assertFalse(BiometricAvailability.UNSUPPORTED.isConfirmedPermanentlyLost());
    }
}
