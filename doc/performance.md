# Performance cookbook

| What you see | Where to start |
| --- | --- |
| My UI skips frames when another app queries my provider. | [Check for synchronous work in the Dart handler](#when-the-provider-app-drops-frames) |
| My app waits a long time for `query()` to return. | [Time the query and cursor reads separately](#when-query-takes-too-long) |
| Only the first request is slow. | [Check what the provider loads at startup](#when-only-the-first-request-is-slow) |
| Small queries are fast, but large ones are slow. | [Return fewer rows and columns](#when-large-results-are-slow) |
| The cursor arrives quickly, but reading its rows is slow. | [Batch reads on the client](#when-reading-the-cursor-is-slow) |
| I get `Calling synchronous invokeMethod on the UI thread`. | [Move the native call off the UI thread](deadlocks.md#calling-from-the-android-main-thread) |
| A worker hangs in `SynchronousMethodChannel` or the app stops responding. | [Check for a deadlock](deadlocks.md#when-a-worker-is-stuck) |
| I cancelled a query, but it keeps running. | [Handle the cancellation signal](#when-cancelling-a-query-has-no-effect) |

## When the provider app drops frames

**Use asynchronous I/O and move expensive computations off the UI thread.**

By default, the [provider and the UI share a thread](threading.md).
The UI can keep drawing frames during a 100 ms asynchronous file read.
Parsing that file on the UI thread can delay the next frame.

### Reading a book catalog

**Read the file asynchronously and use `compute` if parsing is expensive.**

In this example, your [`AndroidContentProvider`](../README.md#configuring-androidcontentprovider)
has a `File` field named `catalog`. The file contains a JSON array of books.
The `/titles` query reads the catalog, parses it in a background isolate
and returns a cursor with one column.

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

Define both helpers outside the class. After `readAsString()` finishes,
[`compute`](https://api.flutter.dev/flutter/foundation/compute.html) sends
only the JSON string to the background isolate.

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
still runs the parser on the same thread. Both `compute` and `Isolate.run`
start a new isolate. For small files, starting it and sending the input
can take longer than parsing the JSON.

The provider isolate still adds the rows and encodes the reply.
If the pauses grow with the number of titles, try
[returning fewer rows](#when-large-results-are-slow).

## When `query()` takes too long

**Time the query and cursor reads separately, then try a smaller request.**

Time how long the client waits for `AndroidContentResolver.instance.query(...)`.
If the cursor arrives quickly,
[check how many calls it takes to read the rows](#when-reading-the-cursor-is-slow).

If you own the provider, reproduce the delay in a profile or release
build. Measure the storage call and the loop that builds the rows separately.
Compare the first request with the next one, then repeat with fewer rows.
A timer inside your Dart handler misses the time it takes to deliver
the request and encode the reply.

If another app owns the provider, request fewer columns or a smaller page
when its API supports that.

## When only the first request is slow

**Register the provider right away and defer unnecessary startup work.**

Measure the delay before Dart enters `query()` separately from the time
it takes to open the database. If the delay comes before `query()`, check
the provider's entrypoint. If the first query opens the database, check
how much data it loads. Looking up one book by ID shouldn't require
reading every title into memory.

Two requests that arrive together can both see `initialized == false` and
try to open the database. Cache the future from the first call so both
requests await the same operation. Clear the cached future on failure
if you want the next request to retry.

## When large results are slow

**Return only the requested columns and split large results into pages.**

Even if a client reads only the first row, the plugin sends the entire
`MatrixCursorData` from Dart to Android before returning the cursor.

* Filter rows and select the requested columns when you fetch the data.
  The [books example](../example_provider/lib/main.dart) always returns
  all three columns, even if the client asks for one.
* For paging on Android 8.0+, override `queryWithExtras`. Read
  `AndroidContentResolver.QUERY_ARG_LIMIT` and `QUERY_ARG_OFFSET`, use a
  stable sort order and fetch only the requested page. The
  [default implementation](../lib/src/android_content_provider.dart)
  forwards selection and sorting but drops the paging arguments.

  Android [requires the total row count](https://developer.android.com/reference/android/content/ContentResolver#EXTRA_TOTAL_COUNT)
  in the cursor extras for every page. The plugin doesn't add it for you.
  Count all matching rows before applying the limit and offset. If
  `totalCount` is unknown, the example below sends `-1`.

  ```dart
  cursor.extras = {
    ...?cursor.extras,
    AndroidContentResolver.EXTRA_TOTAL_COUNT: totalCount ?? -1,
  };
  ```

* For artwork, consider returning a `content://` URI instead of putting
  image bytes in every row. Implement `openFile` so clients can open the
  images they actually display.

If your provider still delays the UI and can work independently of the app,
consider [running it in a separate process](separate_process.md) (experimental).

## When reading the cursor is slow

**Batch column reads with `batchedGet()` and use `commitRange()` for multiple rows.**

Each `commit()` sends a request from Dart to Android. Use
`NativeCursor.batchedGet()` to read several columns in one request.
The [books provider](../example_provider/lib/main.dart) returns `id`,
`title` and `author`. This client reads the title and author together and
closes the cursor even if reading fails.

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
Batching saves calls once you have the cursor. To [reduce the size of
the initial reply](#when-large-results-are-slow), return fewer rows or columns.

## When cancelling a query has no effect

**Send a cancellation signal from the client and stop the work in the provider.**

On the client, pass a fresh `CancellationSignal` to `queryWithSignal` for
each request. Call `cancel()` when you no longer need the result. The
resolver disposes the signal when the call ends.

**Await the query even after cancelling it.** The provider can still
return a cursor. If it does, [close it in a `finally` block](#when-reading-the-cursor-is-slow)
even if you never read a row.

The provider's default `queryWithSignal` calls `query` without passing
the signal. Override `queryWithSignal` and choose how to stop the work.

* If the operation supports cancellation, use `ReceivedCancellationSignal.setCancelListener`
  to stop it when the signal arrives.
* If the handler runs in stages, check `cancelled` between asynchronous steps.
  A long synchronous loop can delay delivery of the signal.

If you override `queryWithExtras`, pass the signal along or handle it there.

[`Future.timeout`](https://api.dart.dev/dart-async/Future/timeout.html) only
limits how long the caller waits. A timed-out write can still succeed, so
retrying it can apply the change twice.
