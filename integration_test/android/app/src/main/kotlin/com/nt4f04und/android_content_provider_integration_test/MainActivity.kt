package com.nt4f04und.android_content_provider_integration_test

import com.nt4f04und.android_content_provider.RegistrableContentObserver
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor
        MethodChannel(messenger, "integration_test/observers").setMethodCallHandler { call, result ->
            result.success(RegistrableContentObserver.get(messenger, call.arguments as String) != null)
        }
    }
}
