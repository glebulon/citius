package com.citius

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingFinalizationTest {
    @Test fun lostCameraWithStaleRecordingCannotLockFilesForever() {
        val policy = RecordingFinalization(100)
        policy.begin(10)
        assertEquals(RecordingFinalization.Decision.WAIT, policy.decide(109, false, true, false, false, false))
        assertEquals(RecordingFinalization.Decision.CAMERA_UNCONFIRMED, policy.decide(110, false, true, false, false, false))
    }

    @Test fun lostCameraWithCachedIdleIsNotConfirmedStopped() {
        val policy = RecordingFinalization(100)
        policy.begin(10)
        assertEquals(RecordingFinalization.Decision.WAIT, policy.decide(20, false, false, false, false, false))
        assertEquals(RecordingFinalization.Decision.CAMERA_UNCONFIRMED, policy.decide(110, false, false, false, false, false))
    }

    @Test fun lateIdleClosesNormallyAndInflightWorkCannotHoldLogsPastDeadline() {
        val policy = RecordingFinalization(100)
        policy.begin(10)
        assertEquals(RecordingFinalization.Decision.WAIT, policy.decide(20, true, false, true, true, false))
        assertEquals(RecordingFinalization.Decision.COMPLETE, policy.decide(30, true, false, false, false, false))
        assertEquals(RecordingFinalization.Decision.CAMERA_UNCONFIRMED, policy.decide(110, true, true, true, true, false))
    }

    @Test fun stuckPhoneVideoCannotLockTelemetryAndNextRunGetsNewDeadline() {
        val policy = RecordingFinalization(100)
        policy.begin(10)
        assertEquals(RecordingFinalization.Decision.WAIT, policy.decide(109, true, false, false, false, true))
        assertEquals(RecordingFinalization.Decision.PHONE_UNCONFIRMED, policy.decide(110, true, false, false, false, true))
        policy.clear()
        policy.begin(200)
        assertEquals(RecordingFinalization.Decision.WAIT, policy.decide(210, false, true, false, false, false))
    }
}
