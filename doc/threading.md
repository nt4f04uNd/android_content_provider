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

The Binder thread or local caller runs the Kotlin `query()`. The main thread
of the provider's process runs the Dart `query()`.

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

You can `await AndroidContentResolver.instance.query(...)` from the UI isolate.
The plugin's [Android resolver](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentResolver.kt)
calls `ContentResolver.query()` on a background task queue. The queue handles
calls from Dart to Android. The provider still needs its main thread to call
Dart, so a local provider's synchronous work can still delay the client's UI.

## How a deadlock can happen

Never block the provider's main thread waiting for a request to that
provider. Even if a worker makes the call, it needs the main thread to
deliver the request to Dart. If each waits for the other, neither can
proceed. See [how to diagnose and prevent deadlocks](deadlocks.md).

## Why keep the current design?

It lets a provider keep one Dart object across requests and receive Android
callbacks even when no activity is running. A provider can use the same
Flutter channel APIs as the rest of the app. The cost is that every request
needs the Android main thread, even if the handler only returns a string.

For a slow parser, move [just the parsing to `compute`](performance.md#reading-a-book-catalog).
For a [deadlock](deadlocks.md), first find out why the main thread is waiting.
A faster parser won't help if the request can't reach Dart in the first place.

### Which options work while the app's main thread is blocked?

Today, only a [separate process](separate_process.md) lets the provider
answer independently of the app's main thread. A background isolate could
do it too if Android could send it requests and receive replies directly.

The first three options use the existing plugin. The other five are
possible changes we considered for [issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20).

Suppose a worker queries the in-memory list of books while the app's main
thread waits for that worker. The provider has already started.

| Approach | Work on the app's main thread | Can the query finish? | Provider state and Android callbacks |
| --- | --- | --- | --- |
| Current `SynchronousMethodChannel` + root isolate | Dispatch, Dart handler and reply | No | One provider instance. Flutter delivers callbacks to its root isolate. |
| [`compute` or `Isolate.run` for one step](performance.md#reading-a-book-catalog) | Dispatch, the rest of the handler and cursor encoding | No | The original provider keeps its state and callbacks. |
| [Separate process](separate_process.md) (experimental) | None. The provider has its own main thread. | Yes | Normal Flutter callbacks in a second Dart VM. The app can't use Dart ports to reach it. |
| [Automatic `compute` for every override](#why-leave-cpu-work-to-the-provider-author) | Dispatch and reply | No | A new isolate per call. Changes to a copied provider don't persist. |
| [Root isolate forwards to a background isolate](#could-the-provider-live-in-a-background-isolate) | Forwarding requests and replies | No | One worker keeps state. The root isolate forwards Android events. |
| [JNIgen alone](#would-jnigen-avoid-the-deadlock) | Dart callback on the root isolate | No | Same provider instance and Flutter callbacks. |
| [JNIgen + background isolate](#would-jnigen-with-a-background-isolate-work) | None if Android calls the worker directly | Yes, in principle | One worker keeps state. Incoming Flutter events need a separate path. |
| [`MethodChannel` + background isolate](#could-a-background-isolate-do-this-without-jnigen) (`take`/`finish` prototype) | None for the request or reply | Yes, in principle | One worker keeps state. Android can reply to the worker but can't push events to it. |

Even a worker that talks directly to Android can get stuck if a plugin it
calls posts work or a reply to the blocked thread.

### Can Dart run on the Binder threads like a native provider?

No. Android can run several Kotlin `query()` calls in parallel on Binder
threads. The plugin sends them all to the same Dart isolate, which runs
one callback at a time until it returns or suspends. Moving that isolate's
work off the UI thread would still leave the callbacks taking turns.

### Would a separate Flutter engine help?

No. The provider already has its own `FlutterEngine`. Changing the
`FlutterEngineGroup` doesn't give it another Android main thread.
Even before Flutter merged the UI and platform threads, the plugin had
to post `MethodChannel.invokeMethod()` to Android's main thread.

### Why leave CPU work to the provider author?

Only the provider knows which part of an operation can run on a copy of
the data. On Android, [`compute`](https://api.flutter.dev/flutter/foundation/compute.html)
and `Isolate.run` start a new isolate for each call. Sending a JSON string
to a parser works well. Sending the provider itself can copy its mutable
state or fail if it holds an object such as an open file handle.

For example, suppose `insert()` adds a book to a copy of the provider's
list. The call succeeds, but the next `query()` still reads the original
list.

### Would JNIgen avoid the deadlock?

No. Replacing `SynchronousMethodChannel` with JNIgen alone would leave
the same dependency on the main thread. [JNIgen runs a Dart callback in
the isolate where it was registered](https://pub.dev/documentation/jnigen/latest/topics/Threading-topic.html).
If the provider registers it on the root isolate, the Binder thread still
waits for that isolate to run on Android's main thread.

Android still needs a `Cursor` before `query()` returns. Whether we use
JNIgen for a Java callback or [`ffigen`](https://pub.dev/packages/ffigen)
for C bindings, the calling thread must wait for the Dart `Future` to finish.

### Could the provider live in a background isolate?

Yes. A long-lived worker could keep the books list and run the handlers
off the UI thread. If the root isolate forwards each request to the worker,
the worker still has to wait for the main thread before it can begin.

The catch is [how Flutter delivers platform messages](https://docs.flutter.dev/perf/isolates#limited-plugin-messages-from-host-platform-to-flutter).
A background isolate can call Android and receive a reply. It can't register
a standard Flutter handler for messages initiated by Android. The plugin
would need another way to deliver cancellation signals. Plugins that send
`EventChannel` updates would need a listener on a root isolate.

### Would JNIgen with a background isolate work?

Yes, in principle. The worker would register the JNIgen callback itself.
For example, Kotlin could send it a request ID and the query arguments.
The worker could then await the Dart handler and send the result back
with that ID. Only the thread waiting for that request would wake up.

Every synchronous callback on the way to `query()` would need to take that
route too. For example, if `onCallingPackageChanged()` still uses the current
channel, the call can get stuck before the worker even sees the query.

### Could a background isolate do this without JNIgen?

Yes. We tried a `MethodChannel` with `BackgroundIsolateBinaryMessenger`.
The worker asks Android for the next request, so Android can deliver it
as a reply. We called the two methods in the prototype `take` and `finish`.

1. The worker calls `take` and awaits the reply. Android saves the pending
   [`MethodChannel.Result`](https://api.flutter.dev/javadoc/io/flutter/plugin/common/MethodChannel.Result.html).
2. When a request arrives, the Android thread handling it replies to
   `take` with the request data, then waits for the answer.
3. The worker sends the answer with `finish`. An Android background task
   queue handles `finish` and wakes the waiting thread.

We tested the message exchange with `ContentResolver.call()` on an Android
14 emulator running Flutter 3.29.2. With the app's main thread blocked,
the worker and the separate process each completed 20 sequential calls.
The current channel in the app process couldn't complete its first call
until the main thread was free.

This test used a minimal provider after startup, without other plugins.
It didn't exercise `query()` or JNIgen. A full implementation would need to match
concurrent replies to requests, handle cancellation and release waiting
callers if the worker exits.

### Why keep a separate process optional?

Setting `android:process=":content_provider"` changes how the app and
provider share data. The provider gets its own main thread and keeps
Flutter's normal callback support, but starts another Dart VM.
`IsolateNameServer` can't connect the two VMs, and Android
`SharedPreferences` doesn't support access from
multiple processes. Check the [storage and IPC requirements](separate_process.md)
before enabling it.
