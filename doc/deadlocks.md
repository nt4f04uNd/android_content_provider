# Avoiding provider deadlocks

The provider needs its process's main thread to [deliver requests to Dart](threading.md#which-threads-handle-a-query).
Never block that thread waiting for a result from the provider, even if
a worker makes the call.

In Flutter, you can `await AndroidContentResolver.instance.query(...)`.
The plugin runs the native call on a background queue, and `await` lets the
main thread handle the request.

## Calling from the Android main thread

If the `IllegalStateException` message includes
`Calling synchronous invokeMethod on the UI thread`, look for a native
`ContentResolver` call to a provider in the same process. Android can run
the provider on the calling thread. If that thread is the main thread, it
would have to deliver the message it's waiting for. The plugin throws
before it can get stuck.

In Kotlin, move the call and the code that reads and closes the cursor to
[`Dispatchers.IO`](https://developer.android.com/kotlin/coroutines).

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

Call `firstTitle(resolver, booksUri)` from a coroutine. The coroutine
suspends until the title arrives, leaving the main thread free. Wrapping
that same call in `runBlocking` on the main thread can deadlock.

## When a worker is stuck

Capture a thread dump during the hang. A worker waiting in
`SynchronousMethodChannel.invokeMethod` is normal while Dart handles the
request. Find the `main` thread in the provider's process and check what
it's waiting for.

If a third-party plugin blocks the main thread and you can't change its
code, check whether [a separate process could break the cycle](separate_process.md#can-a-separate-process-break-a-deadlock).

### The main thread waits for the worker

Suppose the main thread starts a worker to query a local provider, then
calls `Thread.join()` to wait for the worker to finish.

```text
Main thread waits for the worker to finish
    -> worker waits for ContentResolver.query() to return
    -> provider needs the main thread to deliver the query to Dart
```

The plugin only sees a call from the worker, so it can't detect the cycle.
Check the main thread's stack for `Thread.join()`, Java's `Future.get()`
or `runBlocking`. In this case, Dart's `query()` hasn't even started.

Let the worker post the result back when it's ready, or suspend the
calling coroutine as in the [Kotlin example](#calling-from-the-android-main-thread).

### The main thread needs a lock held by the worker

Look for indirect calls to the provider. In the report linked from
[issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20),
a worker was loading artwork from a `content://` URI.

```text
Worker holds a lock and calls openFile()
    -> provider needs main to deliver the request
    -> main needs the worker's lock
```

The stack may show `onCallingPackageChanged()` even before `openFile()`.
The plugin also waits for Dart to handle that callback.

If the main thread is waiting for a lock held by the worker, move the
resolver call outside the lock. For the artwork example, copy the URI under
the lock and release it before loading the image. Reacquire the lock and
check that the track hasn't changed before publishing the result. See
[Android's guidance on locks and Binder](https://source.android.com/docs/core/architecture/ipc/binder-threading#avoid-deadlocks).

### The main thread is free

Check whether the Dart handler is still waiting for I/O or a callback.
A slow [query](performance.md#when-query-takes-too-long) can keep a native
thread waiting without a deadlock. Enough outstanding requests from other
processes can occupy the [entire Binder pool](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding).
