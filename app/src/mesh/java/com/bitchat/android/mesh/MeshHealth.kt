package com.bitchat.android.mesh

import android.os.DeadObjectException

/** Lets the host restart the transport when the Bluetooth stack under a live GATT server or client dies. */
object MeshHealth {
    @JvmStatic
    @Volatile
    var onStackLost: Runnable? = null

    @JvmStatic
    fun check(error: Throwable) {
        var e: Throwable? = error
        while (e != null) {
            if (e is DeadObjectException || e.message?.contains("DeadObjectException") == true) {
                onStackLost?.run()
                return
            }
            e = e.cause
        }
    }
}
