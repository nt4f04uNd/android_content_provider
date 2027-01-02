# How a provider request runs

When another app queries your [books provider](../example_provider/lib/main.dart),
Android calls `ContentProvider.query()` on a Binder thread. That thread has
to return a `Cursor`, so it waits for your Dart `Future<CursorData?>` to finish.

Your Dart `query()` runs on the Android main thread, which also handles your
app's UI by default. While the query awaits a file read, the UI can run.
While it parses the file on that thread, the UI has to wait.

For slow queries, see the [performance cookbook](performance.md).
If a call hangs, [check for a deadlock](deadlocks.md#when-a-worker-is-stuck).

## Why the provider has its own Flutter engine

Android can start the provider before `MainActivity` exists, so it
can't rely on the app's UI isolate. The
[plugin](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentProvider.kt)
starts a `FlutterEngine` on the main thread in [`onCreate()`](https://developer.android.com/reference/android/content/ContentProvider#onCreate()).
The Dart entrypoint creates your [`AndroidContentProvider`](../lib/src/android_content_provider.dart),
which registers a method channel handler. No screen or `runApp()` is needed.

The same object handles every request. In the books example, `insert()`
and `query()` share one in-memory list for the lifetime of the process.

## Which threads handle a query?

Dart's `query()` runs on the main thread of the provider's process.
Which thread runs Kotlin's `query()` [depends on the caller](https://developer.android.com/guide/components/processes-and-threads).

* **Another process.** Android dispatches the call to a thread in the
  provider's Binder pool. The client's calling thread waits for the result.
* **The same process.** Android can call the provider directly. In that
  case, the thread calling `ContentResolver.query()` also runs the provider's
  Kotlin code.

Each engine runs its Dart entrypoint in a separate isolate, called the
root isolate. Since
[Flutter 3.29](https://docs.flutter.dev/resources/architectural-overview),
Flutter merges the UI and platform threads by default on Android. In the
same process, both root isolates take turns on the Android main thread.
Sharing a [`FlutterEngineGroup`](https://docs.flutter.dev/add-to-app/multiple-flutters)
saves resources. Using two groups still leaves one main thread.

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
posts the call to the main thread's event loop. The Binder thread or local
worker waits on a `ConditionVariable` with no timeout. The callback wakes
it with a result or an error.

A second request can enter the same provider while the first is suspended at
`await`. Keep request data in local variables. Use a transaction if a read
and a subsequent write must happen atomically.

### What if the client also uses Flutter?

You can `await AndroidContentResolver.instance.query(...)` from the UI isolate.
The [Android resolver](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentResolver.kt)
runs `ContentResolver.query()` on a background task queue. A local
provider's Dart code still shares the UI thread.

## How a deadlock can happen

A worker needs the main thread to deliver its request to Dart. If the main
thread waits for that worker, both get stuck. See [how to break the cycle](deadlocks.md).

## Why keep the current design?

The current design lets one Dart object handle overlapping requests and
receive events from Flutter plugins. A long-lived worker could keep that
object off the UI thread, but it couldn't receive those events directly.
If only one step is expensive, you can [move that step to `compute`](performance.md#reading-a-book-catalog)
and keep the provider and its listeners on the root isolate.

### Where the provider runs

Suppose one app calls `query()` on the [books provider](../example_provider/lib/main.dart)
while another calls `insert()`. Two Binder threads can run both methods
on the same native provider at once. A [Dart isolate](https://dart.dev/language/concurrency)
runs one callback at a time until it returns or suspends.

| | Native Android | Current plugin | One background isolate | Pool of background isolates | [Separate process](separate_process.md) |
| --- | --- | --- | --- | --- | --- |
| Handler runs on | Binder thread | App's main thread | One worker | Any free worker | Provider's main thread |
| During an async read | Another thread can insert | Same isolate can insert | Same worker can insert | Any free worker can insert | Same isolate can insert |
| During a synchronous sort | Another thread can insert | Insert and UI wait | Insert waits, UI can run | Another worker can insert | Insert waits, UI can run |
| In-memory state | One shared list | One list | One list | One list per worker | One list in the provider process |
| Incoming events | Native callbacks | Flutter delivers to root | Need forwarding | Need routing to the right worker | Flutter delivers to root |
| Communication with the host app | Local Android calls | Same VM, Dart ports | Same VM, Dart ports | Same VM, Dart ports | Separate VM, Binder IPC |
| What starts with the provider | No Flutter engine required | Provider engine | Engine and one worker | Engine and several workers | Process, VM and provider engine |
| Main trade-off | Must protect shared state | Handler and reply encoding can delay frames | Must forward events | Must coordinate separate copies of state | Extra memory and IPC |

Both worker designs would require plugin changes. A pool could run two
CPU-heavy handlers in parallel, but a book added to worker A's list
would be missing from worker B's. The workers would need a shared store
or a single isolate that owns the list.

With the experimental [separate process option](separate_process.md)
(`android:process=":content_provider"`), the provider runs in its own Dart VM.
`IsolateNameServer` can't connect the two VMs, and
`SharedPreferences` doesn't support access from multiple processes.

### Can Dart run on the Binder threads like a native provider?

No. The current `AndroidContentProvider` API needs access to a Dart object
that belongs to one isolate. The experimental
[`NativeCallable.isolateGroupBound`](https://api.dart.dev/dart-ffi/NativeCallable/NativeCallable.isolateGroupBound.html)
allows native code to call Dart from any thread, but the callback can't
capture that mutable object. It also needs a synchronous return value,
whereas `query()` returns a `Future<CursorData?>`.

### Why leave CPU work to the provider author?

Only the provider author knows which work can run on a copy of the data.
On Android, [`compute`](https://api.flutter.dev/flutter/foundation/compute.html)
and [`Isolate.run`](https://api.dart.dev/dart-isolate/Isolate/run.html)
start a new isolate for each call.

| What runs in the new isolate | Benefit | Cost or limitation |
| --- | --- | --- |
| [Your catalog parser](performance.md#reading-a-book-catalog) | Parsing leaves the UI free. The provider keeps its state and listeners. | Building and encoding the cursor still take time on the UI thread. |
| The plugin's reply encoder (experiment) | The UI can draw frames while the worker encodes a large cursor. | Starting an isolate and sending it the rows can make the caller wait longer. |
| Every override, automatically (proposal) | Two CPU-heavy calls could run in parallel. | `insert()` would update a copy of the list. The next `query()` would miss the new book. Some objects, such as open file handles, can't be sent at all. |

We tried moving just the encoder to `compute` in a modified release build
of the books example. With 50,000 rows, the longest gap between Android
frame callbacks fell from 39 to 27 ms, while query time rose from 58 to
63 ms. We measured the gap over the first 200 ms of each request. These
are medians from 16 runs per variant on one Android 14 emulator. For large
results, try [returning fewer rows](performance.md#when-large-results-are-slow)
first.

### How requests get to Dart

Whether a worker can start while the UI is busy depends on how Android
delivers the request. We considered these alternatives for [issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20).

| Request path | Benefit | Cost or limitation |
| --- | --- | --- |
| `SynchronousMethodChannel` → root isolate (current) | Flutter delivers requests and events to the same isolate. | The main thread handles dispatch, Dart code and reply encoding. |
| Root isolate → worker via a Dart port | The worker handles the request. Flutter listeners stay on the root isolate. | Requests and replies make an extra trip between isolates and still pass through the main thread. |
| [JNIgen → root isolate](#would-jnigen-avoid-the-deadlock) | Kotlin can call Dart without `SynchronousMethodChannel`. | A Binder thread still waits for the root isolate to run on the main thread. |
| [JNIgen → worker](#would-jnigen-with-a-background-isolate-work) (request and reply only) | Kotlin can send a request directly to the worker and reuse the existing codec. | The plugin needs JNI bindings and must keep each native request alive until completion. |
| [`MethodChannel` with `take` and `finish`](#could-a-background-isolate-do-this-without-jnigen) (prototype) | A worker can receive requests directly using Flutter's existing APIs. | Android must queue requests until a worker is ready and match replies to callers. |

The plugin uses the first route in both process configurations.

### Could the provider live in a background isolate?

Yes. To overlap requests, a worker would need to accept the next call
before the first `Future` completes.

A worker can [call a Flutter plugin and receive a reply](https://docs.flutter.dev/perf/isolates#limited-plugin-messages-from-host-platform-to-flutter).
It can't register a standard handler for messages initiated by Android.
Our [cancellation signals](../lib/src/cancellation_signal.dart) and
[content observers](../lib/src/content_observer.dart) both use
`setMethodCallHandler`. We'd have to forward those messages from the root
isolate or change how we deliver them. Third-party `EventChannel` listeners
would still need a root isolate.

A plugin called from the worker may still need the app's main thread.

### Would JNIgen avoid the deadlock?

No. [JNIgen runs a Dart callback in the isolate where it was registered](https://pub.dev/documentation/jnigen/latest/topics/Threading-topic.html).
If the caller is already on that isolate's thread, a synchronous callback
can return a result directly. A Binder thread calling the root isolate
still waits for Android's main thread.

Android needs a `Cursor` before `query()` returns. Whether we use JNIgen
for a Java callback or [`ffigen`](https://pub.dev/packages/ffigen) for C
bindings, the calling thread must wait for the Dart `Future` to finish.

### Would JNIgen with a background isolate work?

Yes, in principle. We'd only need bindings for sending requests and
returning results. The worker would register a callback, receive the
encoded query arguments and send the result back with the request ID.
Rewriting `ContentResolver` and `Cursor` with JNIgen wouldn't change
which isolate runs `query()`.

Every synchronous callback on the way to `query()` would need to take that
route too. For example, if `onCallingPackageChanged()` still uses the current
channel, the call can get stuck before the worker even sees the query.

### Could a background isolate do this without JNIgen?

Yes. We tried a `MethodChannel` with `BackgroundIsolateBinaryMessenger`.
In our prototype, the worker asks for the next request so Android can
send it as a reply.

1. The worker calls `take` and awaits the reply. Android saves the pending
   [`MethodChannel.Result`](https://api.flutter.dev/javadoc/io/flutter/plugin/common/MethodChannel.Result.html).
2. When a request arrives, the Android thread handling it replies to
   `take` with the request data, then waits for the answer.
3. The worker sends the answer with `finish`. An Android background task
   queue handles `finish` and wakes the waiting thread.

With the app's main thread blocked, the worker and the separate process
each completed 20 sequential `ContentResolver.call()` requests. The current
channel in the app process stalled on the first call until the thread was free.

We tested a minimal provider after startup on an Android 14 emulator
with Flutter 3.29.2. The test didn't cover `query()`, JNIgen or other
plugins. A full implementation would need to handle concurrent replies,
cancellation and worker exits.
