# How a provider request runs

When another app queries your [books provider](../example_provider/lib/main.dart),
Android calls `ContentProvider.query()` on a Binder thread. That thread has
to return a `Cursor`, so it waits for your Dart `Future<CursorData?>` to finish.

Your Dart `query()` runs on the Android main thread, which also handles your
app's UI by default. While the query awaits a file read, the UI can run.
While it parses the file on that thread, the UI has to wait.

If you're debugging a slow or stuck request, see the [performance cookbook](performance.md).

## Why the provider has its own Flutter engine

Android can start your provider before it creates `MainActivity`. The
provider has to work even if there's no UI isolate to handle the query.

When Android calls [`onCreate()`](https://developer.android.com/reference/android/content/ContentProvider#onCreate())
on the main thread, the [plugin](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentProvider.kt)
starts a `FlutterEngine` for the provider. The configured Dart entrypoint
creates your [`AndroidContentProvider`](../lib/src/android_content_provider.dart),
whose constructor registers a method channel handler. The engine doesn't
need a screen or a call to `runApp()`.

The same Dart object handles subsequent requests. The books provider can
add a book to its in-memory list in `insert()` and find it in the next
`query()`. The list lasts until the process exits.

## Which threads handle a query?

Each engine runs its entrypoint in its own Dart isolate, called the root
isolate. The UI and provider have separate Dart state. Since
[Flutter 3.29](https://docs.flutter.dev/resources/architectural-overview),
Flutter merges the UI and platform threads by default on Android. In the
same process, both root isolates take turns on the Android main thread.
Sharing a [`FlutterEngineGroup`](https://docs.flutter.dev/add-to-app/multiple-flutters)
saves resources. Using two groups still leaves one main thread.

The left side of the diagram shows the thread that runs the Kotlin
`query()`. Which thread that is [depends on the caller](https://developer.android.com/guide/components/processes-and-threads).

* **Another process.** The client's calling thread waits for the result.
  Android delivers the request to a thread from the provider's Binder pool,
  a set of threads that handle calls from other processes.
* **The same process.** Android can call the provider directly. If you run
  `ContentResolver.query()` on a worker thread, that worker runs the provider's
  Kotlin code too.

On the right is the main thread of the process hosting the provider.
Its event loop, the Android main looper, delivers the channel message to Dart.

```text
Native thread in the provider          Android main thread in the provider
(Binder or local worker)               (also runs the provider's root isolate)

query()
  |--- post to main -----------------> MethodChannel.invokeMethod()
  |                                      |
  |                                    Dart query()
  |                                      |
  |                                    await asynchronous I/O
  |    waiting for the result            |  other requests and UI can run
  |                                      |
  |                                    build and encode CursorData
  |                                      |
  |<-- wake up ----------------------- channel reply
  |
build the Android cursor
return to caller
```

Android needs a synchronous result, but `MethodChannel.invokeMethod()`
delivers its reply through a callback. [Flutter requires the call to start
on the main thread](https://docs.flutter.dev/platform-integration/platform-channels#channels-and-platform-threading).
That requirement predates the thread merge.

[`SynchronousMethodChannel`](../android/src/main/kotlin/com/nt4f04und/android_content_provider/SynchronousMethodChannel.kt)
posts the call to the main looper. The Binder thread or local worker waits
on a `ConditionVariable` with no timeout. The callback wakes that thread
with a result or an error. On success, the thread builds the Android cursor
and returns it.

Several Binder threads can wait at once. If one Dart invocation suspends at
`await`, a second request can enter the same provider before the first one
finishes. Keep request data in local variables. Use a transaction if a read
and a subsequent write must happen atomically.

### What if the client also uses Flutter?

When you `await AndroidContentResolver.instance.query(...)`, the plugin's
[Android resolver](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentResolver.kt)
calls `ContentResolver.query()` on a background task queue. This lets the
client's UI keep running while the worker waits. The queue handles calls from
Dart to Android. The provider still needs its main thread to call Dart.

## How a deadlock can happen

A local call from the main thread would put the same thread on both sides
of the diagram. It would wait for a message that only it could deliver.
The plugin detects this and throws `IllegalStateException` before it waits.
[Move the native call to a worker](performance.md#calling-from-the-android-main-thread).

A worker can also end up waiting forever. Suppose it holds a lock while
loading artwork from a `content://` URI. The provider needs the main thread
to process `openFile()`, but the main thread is waiting for that lock.
Neither thread can proceed. The plugin can't detect this cycle.
See [how to read the thread dump](performance.md#when-a-worker-is-stuck).

## Why keep the current design?

With a root isolate, the provider can keep state between calls and receive
callbacks from Android through Flutter's standard channels. This also works
for plugins that send events without an activity. The cost is that even a
trivial query has to wait for the main thread.

For [issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20)
we looked at both the cost of running a query and the risk of deadlock.
A worker can keep the UI responsive during a long computation. It can only
break the deadlock above if Android can reach it while the UI thread is
blocked.

The comparison assumes the provider is already running. You can try the
separate process option today. The other alternatives would require changes
to the plugin.

| How Android reaches Dart | Where the handler runs | Can it start while the app's UI thread is blocked? | Main limitation |
| --- | --- | --- | --- |
| Current method channel | Provider root isolate on the UI thread | No | Synchronous work can delay frames. |
| Method channel, then `compute` for every override | A new isolate per call | No | Mutations to a copy of the provider are lost. |
| Method channel, then forward to one persistent worker | Background isolate | No | The root isolate still has to forward each request. |
| JNIgen callback registered on the root isolate | Provider root isolate on the UI thread | No | The Java caller still waits for the root isolate. |
| Native bridge directly to a persistent worker | Background isolate | Yes | Android callbacks need a new delivery mechanism. |
| [Method channel in a separate process](separate_process.md) | Provider root isolate on its own process's main thread | Yes | A second VM adds memory cost and separates app state. |

### Why leave CPU work to the provider author?

On Android, [`compute`](https://api.flutter.dev/flutter/foundation/compute.html)
and `Isolate.run` are useful for a task like parsing a file. Automatically
running an entire override this way could copy the books list into another
isolate. An `insert()` would then update the copy. Some objects, such as
open file handles, can't cross isolates at all.

### Would JNIgen avoid the deadlock?

[JNIgen](https://pub.dev/documentation/jnigen/latest/topics/Threading-topic.html)
can bypass `MethodChannel`. A callback still runs on the Dart isolate where
it was registered. If a Binder thread calls a callback registered on the
root isolate and needs its return value, it still waits for the main thread.
An FFI bridge would also have to wait for an asynchronous Dart override to
finish before returning the cursor to Android.

### Could the provider live in a background isolate?

A persistent worker could own the books list. To answer queries while the
UI thread is blocked, it would need a direct route to Android for both
requests and replies. Forwarding requests from the root isolate would
still depend on the UI thread.

A [background isolate](https://docs.flutter.dev/perf/isolates#limited-plugin-messages-from-host-platform-to-flutter)
can send a platform message and receive its reply. It can't use Flutter's
standard background messenger to receive events initiated by Android.
Cancellation and event streams would need their own route. A plugin called
by the worker could also post work back to the main thread.

### Why keep a separate process optional?

A separate process keeps Flutter's normal callback support and gives the
provider its own main thread. It also starts another Dart VM and changes
how the app and provider share data. Check the [storage and IPC requirements](separate_process.md)
before enabling this experimental configuration.
