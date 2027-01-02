# Avoiding provider deadlocks

**Keep the provider's main thread free.** When a worker calls the provider,
the plugin [posts the request to the main thread](threading.md#which-threads-handle-a-query) to run Dart.

| What you see | What to do |
| --- | --- |
| A worker hangs in `SynchronousMethodChannel.invokeMethod` | [Check what the main thread is waiting for](#when-a-worker-is-stuck) |
| `Calling synchronous invokeMethod on the UI thread` | [Move the native call to a worker](#calling-from-the-android-main-thread) |

<a name="when-a-worker-is-stuck"></a>

## A worker hangs in `SynchronousMethodChannel.invokeMethod`

**Find `main` in a thread dump of the provider's process during the hang.**
The worker normally waits for Dart. If `main` waits for the same worker,
neither can continue.

### The main thread waits for the worker

```text
┌──────────────┐  waits for worker to finish   ┌──────────────┐
│ Main thread  │ ────────────────────────────► │    Worker    │
│    join()    │ ◄──────────────────────────── │   query()    │
└──────────────┘    waits for Dart on main     └──────────────┘
```

**Let the worker post its result to the main thread** or [suspend the calling coroutine](#calling-from-the-android-main-thread).
Check for `Thread.join()`, `Future.get()` or `runBlocking` on `main`.
While the thread is blocked, Dart's `query()` can't start.

### The main thread needs a lock held by the worker

In the [album artwork example](https://github.com/ryanheise/audio_service/issues/1063)
linked from [issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20),
a worker held a lock while loading a `content://` image. The main thread
needed the same lock to update a notification.

```text
┌──────────────┐  waits for the worker's lock  ┌──────────────┐
│ Main thread  │ ────────────────────────────► │    Worker    │
│ Notification │ ◄──────────────────────────── │ Artwork load │
└──────────────┘    waits for Dart on main     └──────────────┘
```

**[Release the lock](https://source.android.com/docs/core/architecture/ipc/binder-threading#avoid-deadlocks) before loading the artwork.**
Publish the image only if the track hasn't changed.

```text
Worker   Copy URI  ──►  Load artwork  ──►  Check track and publish
Lock       held           released                  held
```

The worker's stack may show `onCallingPackageChanged()`. Android can
call it before `openFile()`, and both methods wait for Dart.

If you can't change the caller, check whether
[a separate process could break the cycle](separate_process.md#can-a-separate-process-break-a-deadlock).

### The main thread is free

**Check whether Dart is waiting for I/O or a callback.** A [slow query](performance.md#when-query-takes-too-long)
can keep a worker waiting without a deadlock. Enough simultaneous requests
from other apps can occupy the [entire Binder pool](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding).

<a name="calling-from-the-android-main-thread"></a>

## `Calling synchronous invokeMethod on the UI thread`

**Move the native call to a worker.** The plugin throws `IllegalStateException`
when a local call would make the main thread wait for itself.

In Flutter, use `await AndroidContentResolver.instance.query(...)`.
The plugin runs the native query on a worker, so the main thread can
handle the request.

```text
Main thread                             Worker
     │                                    │
     ├──── start query and yield ────────►│
     │◄─── post request to main ──────────┤
     │ run Dart query()                   │ waiting for Dart
     ├──── send cursor data ─────────────►│
     │                                    │ build cursor
     │◄─── return result ─────────────────┤
     │ resume caller
```

In Kotlin, use [`withContext(Dispatchers.IO)`](https://developer.android.com/kotlin/coroutines)
to run the query on a worker. Read and close the cursor there too.

<details>
<summary>Kotlin example</summary>

Call `firstTitle(resolver, booksUri)` from a coroutine.

```kotlin
import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

suspend fun firstTitle(resolver: ContentResolver, booksUri: Uri): String? =
    withContext(Dispatchers.IO) {
        resolver.query(booksUri, arrayOf("title"), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            cursor.getString(cursor.getColumnIndexOrThrow("title"))
        }
    }
```

</details>
