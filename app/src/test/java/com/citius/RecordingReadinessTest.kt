package com.citius

import org.junit.Assert.*
import org.junit.Test

class RecordingReadinessTest {
    @Test fun cachedIdleAfterCaptureIsUncertainUntilSaveOrExplicitStop() {
        assertTrue(captureUncertainAfterPoll(true, false, false))
        assertTrue(captureUncertainAfterPoll(false, false, true))
        assertFalse(captureUncertainAfterPoll(false, false, false))
        assertFalse(captureUncertainAfterPoll(false, true, true))
    }
    @Test fun telemetryOnlyAndHealthyIdleCanStage() {
        assertNull(recordingReadinessError(false, false, false, false, false, false))
        assertNull(recordingReadinessError(false, true, true, false, false, false))
    }

    @Test fun cannotConsumeAnotherStageUntilPreviousCaptureHasSettled() {
        assertNotNull(recordingReadinessError(false, true, true, true, false, false))
        assertNotNull(recordingReadinessError(false, true, true, false, true, false))
        assertNotNull(recordingReadinessError(false, true, false, false, false, false))
        assertNotNull(recordingReadinessError(true, false, false, false, false, false))
        assertNotNull(recordingReadinessError(false, false, false, false, false, true))
    }

    @Test fun activeCaptureRequiresSavedFileAndLiveIdleConnection() {
        assertFalse(stopConfirmed(true, true, false, false, true)) // cached idle
        assertFalse(stopConfirmed(true, true, true, false, false)) // lost connection
        assertFalse(stopConfirmed(true, true, true, true, true)) // still working
        assertTrue(stopConfirmed(true, true, true, false, true))
        assertTrue(stopConfirmed(true, false, true, false, true)) // late save after command error
    }

    @Test fun recoveryOfAlreadyIdleCameraStillRequiresAcknowledgedStop() {
        assertFalse(stopConfirmed(false, false, false, false, true))
        assertTrue(stopConfirmed(false, true, false, false, true))
    }
}
