package com.moovie.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceProfileTest {
    @Test fun memoryAndHeapBothLimitConcurrency() {
        assertEquals(DeviceProfile.LOW, DeviceProfile.choose(false, 1024, 192))
        assertEquals(DeviceProfile.LOW, DeviceProfile.choose(true, 4096, 256))
        assertEquals(DeviceProfile.LOW, DeviceProfile.choose(false, 3072, 64))
        assertEquals(DeviceProfile.NORMAL, DeviceProfile.choose(false, 2048, 128))
        assertEquals(DeviceProfile.HIGH, DeviceProfile.choose(false, 3072, 256))
    }
}
