# Avoiding provider deadlocks

**Keep the provider's main thread free.** Even a request from a worker
[needs that thread to run Dart](threading.md#which-threads-handle-a-query).

| What you see | What to do |
| --- | --- |
| A worker hangs in `SynchronousMethodChannel.invokeMethod` | [Check what the main thread is waiting for](#when-a-worker-is-stuck) |
| `Calling synchronous invokeMethod on the UI thread` | [Move the native call to a worker](#calling-from-the-android-main-thread) |

<a name="when-a-worker-is-stuck"></a>

## A worker hangs in `SynchronousMethodChannel.invokeMethod`

**Find `main` in a thread dump of the provider's process.** A worker
waiting for Dart is normal. If `main` waits for the same worker, neither
can continue.

### The main thread waits for the worker

```text
┌──────────────┐  waits for worker to finish   ┌──────────────┐
│ Main thread  │ ────────────────────────────► │    Worker    │
│    join()    │ ◄──────────────────────────── │   query()    │
└──────────────┘    waits for Dart on main     └──────────────┘
```

**Let the worker post the result back** or [suspend the calling coroutine](#calling-from-the-android-main-thread).
A blocking `Thread.join()`, `Future.get()` or `runBlocking` on `main`
can prevent Dart's `query()` from even starting.

### The main thread needs a lock held by the worker

In the [artwork case](https://github.com/ryanheise/audio_service/issues/1063) from
[issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20),
the main thread needs a lock to update a notification. A worker holds
that lock while loading a `content://` image.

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

The worker can get stuck in `onCallingPackageChanged()` even before
`openFile()`. Both call Dart.

If you can't change the caller, check whether
[a separate process could break the cycle](separate_process.md#can-a-separate-process-break-a-deadlock).

### The main thread is free

**Check for pending I/O or a missing callback in Dart.** A [slow query](performance.md#when-query-takes-too-long)
can keep a worker waiting. Enough concurrent requests from other apps
can occupy the [entire Binder pool](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding).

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
to query, read and close the cursor on a worker.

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
