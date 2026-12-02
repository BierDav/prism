package org.matrix.rustsdk

import android.content.Context

/** The Android initialization entry point exported by the Matrix SDK's native library. */
internal object Android {
    init {
        System.loadLibrary("matrix_sdk_ffi")
    }

    @JvmStatic
    external fun init(context: Context)
}
