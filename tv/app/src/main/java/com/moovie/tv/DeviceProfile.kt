package com.moovie.tv

import android.app.ActivityManager
import android.content.Context

/** 根据可用堆和物理内存分档。系统标记低内存时，即使厂商虚报物理内存也走低配。 */
enum class DeviceProfile(val parallel: Int, val rows: Int, val cacheMb: Int, val backdropWidth: Int) {
    LOW(4, 1, 8, 800), NORMAL(10, 2, 16, 1280), HIGH(20, 3, 24, 1920);

    companion object {
        var current = LOW
            private set

        fun choose(lowRam: Boolean, ramMb: Long, heapMb: Int) = when {
            lowRam || ramMb < 1500 || heapMb <= 96 -> LOW
            ramMb < 2600 || heapMb < 192 -> NORMAL
            else -> HIGH
        }

        fun init(context: Context) {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            current = choose(am.isLowRamDevice, info.totalMem / 1048576, am.memoryClass)
        }
    }
}
