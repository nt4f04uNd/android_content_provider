# Performance cookbook

| What you see | Where to start |
| --- | --- |
| Another app queries my provider and my UI skips frames. | [Check what runs inside the Dart override](#when-the-provider-app-drops-frames) |
| My app waits a long time for `query()` to return. | [Find where the time goes](#when-query-takes-too-long) |
| Only the first request is slow. | [Check provider startup](#when-only-the-first-request-is-slow) |
| Small queries are fast, but large ones are slow. | [Reduce the cursor payload](#when-large-results-are-slow) |
| The cursor arrives quickly, but reading its rows is slow. | [Batch reads on the client](#when-reading-the-cursor-is-slow) |
| I get `Calling synchronous invokeMethod on the UI thread`. | [Move the native call off the UI thread](deadlocks.md#calling-from-the-android-main-thread) |
| A worker hangs in `SynchronousMethodChannel` or the app stops responding. | [Check for a deadlock](deadlocks.md#when-a-worker-is-stuck) |
| I cancelled a query, but it keeps running. | [Handle the cancellation signal](#when-cancelling-a-query-has-no-effect) |

## When the provider app drops frames

**Use asynchronous I/O and move expensive computations off the UI thread.**

By default, the [provider and the UI share a thread](threading.md).
While a query awaits an asynchronous file read, the UI can keep drawing
frames, even if the read takes 100 ms. Parsing the file on that thread
can delay the next frame.

### Reading a book catalog

**Read the file asynchronously and use `compute` if parsing is expensive.**

Suppose your [`AndroidContentProvider`](../README.md#configuring-androidcontentprovider)
has a `File` field named `catalog` containing a JSON array of books.
The `/titles` query builds a single-column cursor from the titles the
worker returns.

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

**Time the query and cursor reads separately, then try a smaller request.**

Measure how long you spend awaiting `AndroidContentResolver.instance.query(...)`.
If the cursor arrives quickly, [look at how you read it](#when-reading-the-cursor-is-slow).

If you own the provider, reproduce the delay in a profile or release
build. Time the storage call and the loop that builds the rows separately.
Compare the first request with the next one, then repeat with a smaller
result. The time inside your override excludes work before Dart receives
the call and the time Flutter spends encoding its return value.

If another app owns the provider, request fewer columns or a smaller page
when its API supports that.

## When only the first request is slow

**Register the provider right away and defer unnecessary startup work.**

Time the interval before Dart enters `query()`, then time the first database
open. If the delay comes before `query()`, check the provider's entrypoint.
If the first query opens the database, load only what that query needs.
For example, looking up one book by ID shouldn't require reading every
title into memory.

If two requests arrive together, both can see `initialized == false` and
start opening the database. Cache the future from the first call and have
both requests await it. Clear it on failure if a later request should retry.

## When large results are slow

**Return only the requested columns and split large results into pages.**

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

**Batch column reads with `batchedGet()` and use `commitRange()` for multiple rows.**

Each `commit()` sends a request from Dart to Android. With
`NativeCursor.batchedGet()` you can read several columns in one request.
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
Batching reduces calls after the client receives the cursor. It can't
[shrink the provider's initial reply](#when-large-results-are-slow).

## When cancelling a query has no effect

**Send a cancellation signal from the client and stop the work in the provider.**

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
