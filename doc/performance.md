# Performance cookbook

| What you see | Where to start |
| --- | --- |
| Another app queries my provider and my UI skips frames. | [Check what runs inside the Dart override](#when-the-provider-app-drops-frames) |
| My app waits a long time for `query()` to return. | [Find where the time goes](#when-query-takes-too-long) |
| Only the first request is slow. | [Check provider startup](#when-only-the-first-request-is-slow) |
| Small queries are fast, but large ones are slow. | [Reduce the cursor payload](#when-large-results-are-slow) |
| The cursor arrives quickly, but reading its rows is slow. | [Batch reads on the client](#when-reading-the-cursor-is-slow) |
| I get `Calling synchronous invokeMethod on the UI thread`. | [Move the native call off the UI thread](#calling-from-the-android-main-thread) |
| A worker hangs in `SynchronousMethodChannel` or the app stops responding. | [Check for a deadlock](#when-a-worker-is-stuck) |
| I cancelled a query, but it keeps running. | [Handle the cancellation signal](#when-cancelling-a-query-has-no-effect) |

## When the provider app drops frames

Look for synchronous work in your Dart override. By default, the
[provider and the UI share a thread](threading.md). While a query awaits
an asynchronous file read, the UI can keep drawing frames, even if the read
takes 100 ms. Parsing the file on that thread can delay the next frame.

### Reading a book catalog

Suppose your [`AndroidContentProvider`](../README.md#configuring-androidcontentprovider)
has a `File` field named `catalog` containing a JSON array of books.
The `/titles` query returns one column. If parsing the catalog is expensive,
move the parser to a worker and build the cursor in `query()`.

```dart
@override
Future<CursorData?> query(
  String uri,
  List<String>? projection,
  String? selection,
  List<String>? selectionArgs,
  String? sortOrder,
) async {
  if (uri != 'content://$authority/titles') return null;

  final titles = await readTitles(catalog);
  final cursor = MatrixCursorData(
    columnNames: const ['title'],
    notificationUris: [uri],
  );
  for (final title in titles) {
    cursor.addRow([title]);
  }
  return cursor;
}
```

Define these helpers outside the class. `readAsString()` reads the file
asynchronously. [`compute`](https://api.flutter.dev/flutter/foundation/compute.html)
passes just the JSON string to another isolate.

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

Marking `query` as `async` or wrapping `jsonDecode` in `Future(() => ...)`
would still run the parser on the same thread. Use `compute` or `Isolate.run`
for the expensive part. For a small file, starting an isolate and sending
the input may cost more than parsing it.

The loop that adds rows and the encoding of the reply still run on the
provider isolate. If the pauses grow with the number of titles, try
[returning fewer rows](#when-large-results-are-slow).

## When `query()` takes too long

Time the call to `AndroidContentResolver.instance.query(...)` separately
from the code that reads the returned cursor. If the cursor arrives quickly,
[look at how you read it](#when-reading-the-cursor-is-slow).

If you own the provider, reproduce the delay in a profile or release
build. Time the storage call and the loop that builds the rows separately.
Compare the first request with the next one, then repeat with a smaller
result. The time inside your override excludes work before Dart receives
the call and the time Flutter spends encoding its return value.

If another app owns the provider, request fewer columns or a smaller page
when its API supports that.

## When only the first request is slow

Time the interval before Dart enters `query()`, then time the first database
open. If the delay comes before `query()`, check the provider's entrypoint.
Register the provider right away. If the first query opens the database,
load only what that query needs. For example, looking up one book by ID
shouldn't require reading every title into memory.

If two requests arrive together, both can see `initialized == false` and
start opening the database. Cache the future from the first call and have
both requests await it. Clear it on failure if a later request should retry.

## When large results are slow

Even if a client reads only the first row, the plugin sends the entire
`MatrixCursorData` from Dart to Android before returning the cursor.

* Filter rows in storage and honor the requested projection. The
  [books example](../example_provider/lib/main.dart) always returns all
  three columns, even if the client asks for one.
* For paging on Android 8.0+, override `queryWithExtras`. Read
  `AndroidContentResolver.QUERY_ARG_LIMIT` and `QUERY_ARG_OFFSET`, use a
  stable sort order and fetch only the requested page. The
  [default implementation](../lib/src/android_content_provider.dart)
  forwards selection and sorting but drops the paging arguments.
* For artwork, consider returning a `content://` URI instead of putting
  image bytes in every row. Implement `openFile` so clients can open the
  images they actually display.

If your provider still delays the UI and can work independently of the app,
consider the [experimental separate process configuration](separate_process.md).

## When reading the cursor is slow

Each `commit()` sends a request from Dart to Android. Group the columns you
need in one `NativeCursor.batchedGet()`. For example, in the
[books provider](../example_provider/lib/main.dart), the columns are
`id`, `title` and `author`. This client reads the title and author together
and closes the cursor even if reading fails.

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
Batching reduces calls after the client receives the cursor. It can't
[shrink the provider's initial reply](#when-large-results-are-slow).

## Calling from the Android main thread

If you see `Calling synchronous invokeMethod on the UI thread`, look for a
native call to `ContentResolver` in the same process as the provider.
Android can call the provider directly on that thread. The plugin throws
`IllegalStateException` because [waiting there would deadlock](threading.md#how-a-deadlock-can-happen).

In Kotlin, move the query and the code that uses the cursor to a worker.
With coroutines, let the caller suspend while `Dispatchers.IO` does the work.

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

Avoid `runBlocking` on the main thread. It can leave the worker waiting
for the very thread that is waiting for it. In Flutter, you can directly
`await` the plugin's `AndroidContentResolver` methods. The plugin already
makes the native call on a background queue.

## When a worker is stuck

Capture a thread dump during the hang. A worker waiting in
`SynchronousMethodChannel.invokeMethod` is normal while Dart handles a
request. Find the main thread in the provider process and check what
it's waiting for.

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

If the main thread is free, check whether the Dart handler is still waiting
for I/O or a callback. A handler that never completes ties up one native
thread per request. Enough slow requests from other processes can occupy
the [entire Binder pool](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs#content-provider-not-responding).

## When cancelling a query has no effect

On the client, pass a fresh `CancellationSignal` to `queryWithSignal` for
each request. Call `cancel()` when you no longer need the result. The
resolver disposes the signal when the call ends.

In the provider, the default `queryWithSignal` calls `query` without passing
the signal. Override `queryWithSignal` to register a listener with
`ReceivedCancellationSignal.setCancelListener` that stops the underlying
operation, or check `cancelled` between asynchronous steps. If you handle
`queryWithExtras` yourself, pass the signal along or handle it there.
A long synchronous loop can delay delivery of the signal.

[`Future.timeout`](https://api.dart.dev/dart-async/Future/timeout.html) only
limits how long the caller waits. A timed-out write can still succeed, so
retrying it can apply the change twice.
