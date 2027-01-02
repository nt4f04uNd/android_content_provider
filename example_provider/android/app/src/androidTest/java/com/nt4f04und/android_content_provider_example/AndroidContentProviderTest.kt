package com.nt4f04und.android_content_provider_example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@LargeTest
@RunWith(AndroidJUnit4::class)
class AndroidContentProviderTest {
    @Test
    fun recreatingActivityDestroysOldUiEnginesAndKeepsProviderRunning() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var uiEngine: FlutterEngine
            scenario.onActivity { uiEngine = it.uiEngine() }
            repeat(3) {
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertNull(
                        "Previous UI engine survived activity recreation",
                        FlutterEngine.engineForId(uiEngine.engineId)
                    )
                    uiEngine = activity.uiEngine()
                }
            }
        }

        // Query on the instrumentation thread so Dart can answer on the main thread.
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        val books = Uri.parse("content://${MyAndroidContentProvider::class.java.name}/books")
        resolver.query(books, null, null, null, null).use { cursor ->
            assertEquals(10, cursor?.count)
        }
    }

    private fun MainActivity.uiEngine(): FlutterEngine {
        val view = checkNotNull(findViewById<FlutterView>(FlutterActivity.FLUTTER_VIEW_ID))
        return checkNotNull(view.attachedFlutterEngine)
    }
}
