# Performance cookbook

Measure **request latency** and **UI frame times** separately. A query can
spend 100 ms waiting for asynchronous I/O while frames keep rendering. A much
shorter synchronous loop on the [provider's main thread](threading.md) can
delay a frame.

Reproduce the issue in a profile or release build. Time the entire resolver
call on the client, then the storage operation and row construction inside
the provider. Compare the first call with repeated calls. Use a small result
and a large one while the UI is animating. A timer inside the Dart override
misses the cost of encoding the reply after the override returns.

## Calling the provider throws on the UI thread

If the error contains `Calling synchronous invokeMethod on the UI thread`,
check the **native caller**. A local Android `ContentResolver` call can enter
the provider on the same thread. Run the whole operation on a worker, including
reading and closing the cursor. With Kotlin coroutines, use `Dispatchers.IO`.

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

Let the calling coroutine suspend. Using `runBlocking` on main to wait for
the worker can deadlock. Flutter clients can directly `await` the plugin's
`AndroidContentResolver` methods.

## A background call hangs or the app stops responding

Capture a thread dump during the hang. Inspect the provider's main thread
alongside threads waiting in `SynchronousMethodChannel.invokeMethod`. A waiting
thread by itself is normal. Look for a cycle like the one in [issue #20](https://github.com/nt4f04uNd/android_content_provider/issues/20).

```text
Worker holds a lock and calls openFile()
    -> provider needs main to deliver the request
    -> main needs the worker's lock
```

Copy the inputs under the lock, release it, perform the resolver call, then
reacquire the lock to publish the result if it is still current. Check for
indirect calls too, such as loading artwork from a `content://` URI. See
[Android's guidance on locks and Binder](https://source.android.com/docs/core/architecture/ipc/binder-threading#avoid-deadlocks).

If main is free, check whether a Dart handler is waiting indefinitely for
I/O or another callback. Enough slow requests can occupy the
[entire Binder pool](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding).

## The first query is slow

Keep the provider entrypoint short. Construct the provider immediately so it
can receive calls. Defer opening databases and loading indexes until needed.
If several requests can arrive together, have them await the same initialization
future. A flag set after an `await` allows two requests to start initialization.
Decide how to retry if that future fails.

## The UI stutters during a query

Use asynchronous file and database APIs. Marking an override `async` or wrapping
a loop in `Future(() => ...)` still runs that loop on the provider isolate.
If profiling points to CPU work, move just that step into [`compute`](https://api.flutter.dev/flutter/foundation/compute.html)
or `Isolate.run`. This example parses a local JSON array of books off main.

```dart
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';

List<String> parseTitles(String source) {
  final books = jsonDecode(source) as List<dynamic>;
  return [for (final book in books) book['title'] as String];
}

Future<List<String>> readTitles(File file) async {
  final source = await file.readAsString();
  return compute(parseTitles, source);
}
```

Pass only the data needed by the computation. Keep provider state, channels
and cancellation listeners in the provider isolate. For small jobs, isolate
startup and copying inputs may cost more than the computation.

## The database is fast but a large query is slow

The plugin transfers the entire `MatrixCursorData` in one channel reply before
Android returns the cursor. Moving row construction to a worker still leaves
reply encoding on the provider isolate.

* Apply filters and the requested projection before building rows. The
  [books example](../example_provider/lib/main.dart) always returns all three
  columns. A narrower projection only helps if the provider honors it.
* If your API supports paging, use a stable sort order and fetch one page
  from storage. On Android 8.0+, override `queryWithExtras` to handle
  `AndroidContentResolver.QUERY_ARG_LIMIT` and `QUERY_ARG_OFFSET` explicitly.
  The [default implementation](../lib/src/android_content_provider.dart)
  forwards selection and sorting and drops these paging arguments.
* For large files such as artwork, return a content URI in the cursor and
  implement `openFile` to serve the file on demand.

## Reading the cursor takes many channel calls

On the client, batch reads with `NativeCursor.batchedGet()`. For the
[books provider](../example_provider/lib/main.dart), columns 1 and 2 contain
the title and author. Read both in one call after positioning the cursor.

```dart
import 'package:android_content_provider/android_content_provider.dart';

Future<List<Object?>?> firstBook(String booksUri) async {
  final cursor = await AndroidContentResolver.instance.query(uri: booksUri);
  if (cursor == null) return null;
  try {
    if (!await cursor.moveToFirst()) return null;
    return await cursor.batchedGet().getString(1).getString(2).commit();
  } finally {
    await cursor.close();
  }
}
```

For multiple rows, see [`commitRange` in the client example](../example/lib/books_page.dart).
Batching reduces client channel calls. Only the provider can shrink the
initial reply.

## Cancelled requests keep doing work

Use `queryWithSignal` with a fresh `CancellationSignal` per request. The
resolver disposes it when the call ends. In the provider, override
`queryWithSignal` and use `ReceivedCancellationSignal.setCancelListener` to
cancel the underlying operation, or check `cancelled` between asynchronous
steps. The default delegates to `query` without the signal. A running
synchronous loop can delay delivery of cancellation itself.

[`Future.timeout`](https://api.dart.dev/dart-async/Future/timeout.html) stops
the caller waiting. The operation may still complete, so retrying a timed-out
write can apply it twice.

If an independent provider still delays the app's UI, evaluate the
[experimental separate process configuration](separate_process.md).
