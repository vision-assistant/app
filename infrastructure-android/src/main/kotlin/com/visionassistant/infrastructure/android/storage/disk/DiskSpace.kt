package com.visionassistant.infrastructure.android.storage.disk

import android.os.StatFs
import java.io.File

/** Space the app can use now, excluding evictable caches. */
internal object DiskSpace {
    fun availableAt(directory: File): Long = StatFs(directory.absolutePath).availableBytes
}
