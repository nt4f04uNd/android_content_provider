# How a provider request runs

Android's `ContentProvider.query()` is synchronous. Your Dart override returns
a `Future<CursorData?>`. The plugin **blocks the native thread that entered
the provider** until Dart replies. The provider's main thread must stay free
to handle messages.

If you're investigating a stall, start with the [performance cookbook](performance.md).

## Startup

Android calls [`onCreate()`](https://developer.android.com/reference/android/content/ContentProvider#onCreate())
on the main thread of the process hosting the provider. This can happen before
any activity exists. The [Android implementation](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentProvider.kt)
starts a dedicated, headless `FlutterEngine` from a `FlutterEngineGroup` for
each provider. Its root isolate runs the configured Dart entrypoint. Constructing
the [Dart provider](../lib/src/android_content_provider.dart) registers the
method channel handler. No screen or `runApp()` is required.

The engine and provider instance serve subsequent requests for the lifetime
of the process. Sharing the [engine group](https://docs.flutter.dev/add-to-app/multiple-flutters)
with the UI saves resources. Each engine still has its own root isolate and
Dart state.

## One query, from Android to Dart and back

[Android](https://developer.android.com/guide/components/processes-and-threads)
can dispatch requests from other processes concurrently on Binder pool threads.
A call from the same process can enter the provider on the caller's own thread.
In a native provider each of these threads could query a database directly.
Here they all send requests to the same Dart isolate. The diagram follows one
request with Flutter's merged UI and platform threads.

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

[`SynchronousMethodChannel`](../android/src/main/kotlin/com/nt4f04und/android_content_provider/SynchronousMethodChannel.kt)
posts the call because [Flutter requires Android to invoke channels on the main thread](https://docs.flutter.dev/platform-integration/platform-channels#channels-and-platform-threading).
The native thread waits for a result or an error, with no built-in timeout.
Entering this bridge on the provider's main thread throws `IllegalStateException`.
Blocking that thread would prevent it from delivering its own request.

The same wait applies to `insert()`, `getType()`, `openFile()` and
`onCallingPackageChanged()` when Android invokes it. Memory notifications
such as `onTrimMemory()` are posted without waiting for a reply.

## What can run concurrently?

* **Provider and UI.** [Flutter has merged the UI and platform threads](https://docs.flutter.dev/resources/architectural-overview)
  by default on Android since 3.29. In one process,
  synchronous Dart work in either root isolate takes time on the same main
  thread. This includes encoding large replies. Using a different engine group
  still leaves both on that thread. The channel already needed the main thread
  for dispatch before the merge.
* **Two requests.** One provider isolate executes one piece of Dart code at a
  time. While a query awaits I/O, another query or insert can run on the same
  provider object. Keep request data local and use transactions for updates
  that must be atomic. Each outstanding synchronous request still occupies its
  native thread.
* **Dart calling Android.** The [resolver](../android/src/main/kotlin/com/nt4f04und/android_content_provider/AndroidContentResolver.kt)
  handles Dart requests on a non-serial Android background task queue.
  A Flutter client can `await AndroidContentResolver.instance.query(...)`.
  The queue controls Android handlers for incoming Dart calls. Calls in the
  opposite direction still follow the diagram above.

## Why this is the default

One long-lived root isolate lets a provider keep state between calls and
receive platform messages, including cancellation callbacks. It can use
plugins that work without an attached activity. The trade-off is that every
request depends on the main thread, even when the Dart handler is fast.

We considered these alternatives for [issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20).

| Alternative | Benefit | Why it isn't the default |
| --- | --- | --- |
| Run every override in [`compute`](https://api.flutter.dev/flutter/foundation/compute.html) or `Isolate.run` | Parallel CPU work | Each call starts an isolate. Capturing the provider can copy mutable state or fail on unsendable objects. An `insert()` on a copy would leave the original unchanged. |
| Keep a [background isolate](https://docs.flutter.dev/perf/isolates#limited-plugin-messages-from-host-platform-to-flutter) alive | Run computation off main and keep state in the worker | Forwarding from the root isolate still needs main. The standard background messenger cannot receive unsolicited platform messages, so cancellation callbacks and event streams would need a different path. |
| Replace the channel with [JNIgen](https://pub.dev/documentation/jnigen/latest/topics/Threading-topic.html) or an FFI bridge | Bypass `MethodChannel` dispatch | A cross-thread JNIgen callback that returns a value waits for its registering isolate. Registering it on the root isolate retains the main-thread dependency. Android still needs a synchronous result. |
| [Separate process](separate_process.md) | Give the provider its own main thread | Requires a second runtime and interprocess communication. Storage and other plugins must support this configuration. |

Even a direct bridge to a worker can end up waiting for main if a plugin
called by the worker posts its own work or its reply there.
