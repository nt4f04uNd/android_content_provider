# Running a provider in a separate process

**Experimental for this plugin.** In a modified release build of the books
example on one Android 14 emulator, moving the provider reduced UI stalls
during large queries from another process. This test covered warm queries.
It did not measure memory use or cold starts, or validate the configuration
with third-party plugins in production.

Consider this option if the provider can answer requests independently and
profiling shows that it competes with the app for main-thread time. Start
with the [performance cookbook](performance.md) for slow storage, large
results and lock contention.

## What changes

The [request path](threading.md) stays the same. Android gives the provider
its own main thread and Binder thread pool. The provider's Dart code and
channel callbacks can make progress even when the app's main thread is busy.
In turn, encoding a large cursor no longer occupies the app's main thread.

```text
Default process                       Private process :content_provider
  Android main thread                   Android main thread
  Dart VM                               Dart VM
    FlutterEngine for the UI              Headless FlutterEngine for the provider
      App root isolate                      Provider root isolate

  ContentResolver  -------- Binder ------> ContentProvider
```

The provider already has its own engine in the default setup. Moving it
starts a separate Dart VM when needed. The headless engine runs the provider
entrypoint without creating a second activity or rendering a UI.

A synchronous caller still waits. Calling from the app's main thread can
freeze the UI. A provider that calls back into a blocked app can deadlock.
Long synchronous work also delays other requests in the provider.

## Try it

Add [`android:process`](https://developer.android.com/guide/topics/manifest/provider-element#proc)
to the existing `<provider>` in `AndroidManifest.xml`. Leave the authority,
export settings, permissions and Dart entrypoint unchanged.

```diff
 <provider
     android:name=".MyAndroidContentProvider"
+    android:process=":content_provider"
     android:authorities="com.example.myapp.MyAndroidContentProvider"
     android:exported="false" />
```

The leading colon makes the process private to the app. Android starts
it on demand. Keep the attribute on the provider only. Setting it on
`<application>` would change the default process for other components too.
Remove the attribute and rebuild to return to the default setup.

## Check the trade-offs

* **Memory and startup.** Expect higher total memory use when both processes
  are alive. Each has its own runtime, heaps and plugin state. They cannot
  share a [`FlutterEngineGroup`](https://docs.flutter.dev/add-to-app/multiple-flutters).
  Opening the UI alone can avoid starting the provider, but the first request
  may have to start a process and [initialize Flutter](https://api.flutter.dev/javadoc/io/flutter/embedding/engine/FlutterEngine.html).
  [Android counts cold startup](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding)
  toward a remote query's ANR timeout.
* **Communication.** Calls from your own app now cross Binder. Dart ports and
  `IsolateNameServer` cannot connect separate VMs. Native singletons and
  in-memory caches are also process-local. Use `ContentResolver` operations
  such as `query()` or `call()` for data and `notifyChange()` with a content
  observer for invalidation.
* **Storage.** Both processes can access the app's files. Android
  [`SharedPreferences`](https://developer.android.com/reference/android/content/SharedPreferences)
  does not support access across processes. Check the actual storage backend
  used by each plugin. One option is to let the provider own all reads and
  writes and make the app go through the resolver.
* **Initialization and lifetime.** Each process gets its own `Application`.
  Review startup code for SDKs, scheduled work and plugin registration.
  [`Application.onCreate()`](https://developer.android.com/reference/android/app/Application#onCreate())
  can run after the provider's `onCreate()`. The provider must work without
  an activity and tolerate either process restarting independently.

## Verify before shipping

1. Test a first request with the UI closed, then repeated and concurrent
   requests with the UI animating. Compare latency and frame times against
   the same workload in the default configuration.
2. With both components active, use `adb shell ps -A` to find the two process
   IDs. Run `adb shell dumpsys meminfo <pid>` for each and compare their
   [combined PSS](https://developer.android.com/tools/dumpsys#meminfo)
   with the original single process.
3. Check that updates are visible on both sides, observers fire, and reads
   still work after a process restart. Exercise the plugins your provider
   actually uses on a physical device.
