# Running a provider in a separate process

**Experimental.** A separate process gives the provider its own main thread.
Consider it if queries cause your app to drop frames and the provider can
answer them without calling back into the UI.

If the problem is a slow query, start with the [performance cookbook](performance.md).
The caller still waits for the result, even across processes.

## What changes for the app?

By default, the [provider's Dart code](threading.md) runs on the same
thread as your UI. For example, while the provider encodes a large cursor,
the UI can't start work on the next frame. With the provider in its own
process, the two can run at the same time.

```text
Default process                       Private process :content_provider
  Android main thread                   Android main thread
  Dart VM                               Dart VM
    FlutterEngine for the UI              Headless FlutterEngine for the provider
      App root isolate                      Provider root isolate

  ContentResolver  -------- Binder ------> ContentProvider
```

The provider already has its own `FlutterEngine`. In a separate process
it also has its own Dart VM and Binder thread pool. Android can start the
provider without starting the UI process. The provider's engine runs its
Dart entrypoint without an activity or a second UI.

Keep native resolver calls off the app's main thread. A synchronous call
there still freezes the UI until the provider replies. If the provider
needs a callback from that blocked thread, the two processes can deadlock.
Slow synchronous work inside the provider can also delay other requests.

## What does the provider share with the app?

* **In-memory data.** Each process gets its own native singletons and
  caches. Dart ports and `IsolateNameServer` can't connect two VMs.
  Calls from your app now use Binder for interprocess communication (IPC).
  Use `ContentResolver` methods such as `query()` or `call()` to read data,
  and `notifyChange()` with a content observer to tell clients to refresh.
* **Storage.** Both processes can open the app's files, but Android
  [`SharedPreferences`](https://developer.android.com/reference/android/content/SharedPreferences)
  doesn't support access from multiple processes. Check which storage
  backend each plugin uses. If both sides need the same preferences, you
  can keep all reads and writes in the provider and have the app use the resolver.
* **App startup.** Android creates an `Application` in each process. Check
  whether that would initialize an SDK or schedule the same work twice.
  The provider's `onCreate()` can run before
  [`Application.onCreate()`](https://developer.android.com/reference/android/app/Application#onCreate()).
  Its plugins must work without an activity.

## Memory and startup time

Expect higher memory use while both processes are alive. Each has its own
runtime and heaps, and the two engines can't share a
[`FlutterEngineGroup`](https://docs.flutter.dev/add-to-app/multiple-flutters).

Opening the UI no longer starts the provider automatically. The first request
may have to start a process and [initialize Flutter](https://api.flutter.dev/javadoc/io/flutter/embedding/engine/FlutterEngine.html)
even if the UI is already open. [Android includes startup time](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding)
when deciding whether a remote provider has stopped responding.

## Try it

Add [`android:process`](https://developer.android.com/guide/topics/manifest/provider-element#proc)
to your existing `<provider>` in `AndroidManifest.xml`. Keep your authority,
export settings, permissions and Dart entrypoint unchanged.

```diff
 <provider
     android:name=".MyAndroidContentProvider"
+    android:process=":content_provider"
     android:authorities="com.example.myapp.MyAndroidContentProvider"
     android:exported="false" />
```

The leading colon makes the process private to the app. Android starts it
on demand. Putting the attribute on `<application>` would change the default
process for other components too. To switch back, remove the attribute from
`<provider>` and rebuild.

## Verify before shipping

We tested a modified release build of the books example on one Android 14
emulator. Once the provider was running, large queries from another process
caused fewer UI stalls. That test didn't cover cold starts, memory use or
third-party plugins in production.

1. Time the first request after a cold start, then repeat it with the UI
   animating. Try simultaneous requests. Compare query times and UI frame
   times with and without `android:process`.
2. With both processes running, find their IDs using `adb shell ps -A`.
   Run `adb shell dumpsys meminfo <pid>` for each. Add their
   [PSS values](https://developer.android.com/tools/dumpsys#meminfo) to account
   for shared memory and compare the total with the original single process.
3. On a physical device, check the plugins your provider uses. Update data
   from one process and read it from the other. Verify that observers fire
   and that the app still sees current data after either process restarts.
