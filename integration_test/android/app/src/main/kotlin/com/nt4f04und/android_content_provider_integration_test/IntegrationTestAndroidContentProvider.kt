package com.nt4f04und.android_content_provider_integration_test

import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import com.nt4f04und.android_content_provider.AndroidContentProvider

class IntegrationTestAndroidContentProvider : AndroidContentProvider() {
    override val authority: String = "com.nt4f04und.android_content_provider_integration_test.IntegrationTestAndroidContentProvider"
    override val entrypointName = "integrationTestContentProviderEntrypoint"

    @Volatile private var pendingOpen: CancellationSignal? = null

    // File descriptors stay in the test app. The plugin's Dart resolver doesn't expose them.
    override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
        val uri = Uri.parse("content://${this.authority}/file")
        when (method) {
            "writeFile" -> {
                // Call the two-argument overload explicitly. Android can otherwise pass a null signal.
                val fd = checkNotNull(openFile(uri, "wt"))
                ParcelFileDescriptor.AutoCloseOutputStream(fd).use {
                    it.write(checkNotNull(extras?.getByteArray("bytes")))
                }
                return null
            }
            "readFile" -> {
                val signal = if (arg == "cancellable") CancellationSignal() else null
                pendingOpen = signal
                try {
                    // openFileDescriptor("r") can go through openTypedAssetFile and lose the signal.
                    val client = checkNotNull(context!!.contentResolver.acquireContentProviderClient(uri))
                    val bytes = client.use {
                        val fd = checkNotNull(it.openFile(uri, "r", signal))
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream -> stream.readBytes() }
                    }
                    return Bundle().apply { putByteArray("bytes", bytes) }
                } finally {
                    pendingOpen = null
                }
            }
            "cancelOpenFile" -> {
                checkNotNull(pendingOpen).cancel()
                return null
            }
            else -> return super.call(authority, method, arg, extras)
        }
    }
}