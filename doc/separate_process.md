# Running a provider in a separate process

**Experimental.** Consider a separate process if your app drops frames
while the provider handles requests. It can also [break a deadlock](#can-a-separate-process-break-a-deadlock)
if you can't change a caller that blocks your app's main thread.

The caller still waits for the result, even across processes. If the
query itself is slow, start with the [performance cookbook](performance.md).

## What changes for the app?

The provider gets its own Android main thread. It can handle requests
while the app's main thread is busy, and the UI can draw frames while
the provider encodes a large cursor.

### Default setup

The UI and the [provider](threading.md) already have separate Flutter
engines. Their root isolates take turns on one Android main thread.

```text
Default process
  Android main thread shared by both root isolates
  Dart VM
    FlutterEngine for the UI          Headless FlutterEngine for the provider
      App root isolate                  Provider root isolate

  ContentResolver ---- local call ---> ContentProvider
```

### With `android:process=":content_provider"`

Your app now sends the request through Binder. In the provider process,
a Binder thread receives the request and posts it to the main thread.

```text
Default process                       Private process :content_provider
  Android main thread                   Android main thread
  Dart VM                               Dart VM
    FlutterEngine for the UI              Headless FlutterEngine for the provider
      App root isolate                      Provider root isolate

  ContentResolver  -------- Binder ------> ContentProvider
```

Android can start the provider while the UI process is stopped. The
provider's `FlutterEngine` runs the Dart entrypoint without an activity
or a second UI.

## Can a separate process break a deadlock?

Yes, if the provider can finish the request on its own main thread
while the app's main thread is blocked.
If you control the caller, [fix the wait there first](deadlocks.md#when-a-worker-is-stuck).

Suppose a media plugin holds a lock while it loads album artwork from
your provider. The app's main thread needs the lock to update a notification.
By default, that same thread has to run the Dart `openFile()` handler
before the plugin can get the file and release the lock.

In a separate process, the provider can run the handler on its own main
thread. The plugin gets the file and releases the lock. If the handler
needs the app's blocked main thread to look up the path, the deadlock remains.

Keep native resolver calls off the app's main thread. A synchronous call
there still freezes the UI until the provider replies. Slow synchronous
work inside the provider can also delay other requests.

## What does the provider share with the app?

Both processes can access the same app files. Each has its own memory,
Dart VM and Android `Application`.

* **In-memory data.** Each process has its own native singletons and
  caches. Dart ports and `IsolateNameServer` can't connect two VMs.
  Calls from your app to the provider now use Binder for interprocess
  communication (IPC). Read data through `ContentResolver` with `query()`
  or `call()`. To tell clients to refresh, call `notifyChange()` in the
  provider and register a content observer in the client.
* **Storage.** Android
  [`SharedPreferences`](https://developer.android.com/reference/android/content/SharedPreferences)
  doesn't support access from multiple processes. Check which storage
  backend each plugin uses. If both processes need the same preferences,
  one option is to keep all reads and writes in the provider. The app
  can then access the preferences through the resolver.
* **Private settings.** A private process can still host an exported
  provider. For app-only settings, set [`android:exported="false"`](https://developer.android.com/guide/topics/manifest/provider-element#exported)
  and avoid granting other apps access to those URIs. If you export the
  provider, check the caller's permissions for each operation. For
  [`call()`](https://developer.android.com/reference/android/content/ContentProvider#call(java.lang.String,%20java.lang.String,%20java.lang.String,%20android.os.Bundle)),
  Android checks access to the provider but can't enforce read or write
  permissions for the requested operation.
* **App startup.** Startup code can run in both processes. Check whether
  this would initialize an SDK or schedule a job twice.
  The provider's `onCreate()` can run before
  [`Application.onCreate()`](https://developer.android.com/reference/android/app/Application#onCreate()).
  The provider's plugins must work without an activity.

## Memory and startup time

Expect higher memory use while both processes are alive. Each has its own
runtime and heaps, and the two engines can't share a
[`FlutterEngineGroup`](https://docs.flutter.dev/add-to-app/multiple-flutters).

Opening the UI no longer starts the provider automatically. The first
request may have to wait for the provider process to start and
[initialize Flutter](https://api.flutter.dev/javadoc/io/flutter/embedding/engine/FlutterEngine.html),
even if the UI is already open.
[Android counts that startup time](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding)
when deciding whether a remote provider has stopped responding.

## Try it

Add [`android:process`](https://developer.android.com/guide/topics/manifest/provider-element#proc)
to your existing `<provider>` in `AndroidManifest.xml`. Moving the provider
leaves its authority, export settings, permissions and Dart entrypoint unchanged.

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
emulator. After startup, we sent large queries from another process.
The app's UI stalled less often with the provider in its own process.
We didn't test cold starts, memory use or third-party plugins in production.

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
