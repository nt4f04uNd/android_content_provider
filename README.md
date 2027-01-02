# android_content_provider [![pub package](https://img.shields.io/pub/v/android_content_provider.svg)](https://pub.dev/packages/android_content_provider)

This plugin exposes ContentProvider and related ContentResolver APIs on Android.

* To read or update data from an existing provider, use `AndroidContentResolver`. See the [client example](example/lib/books_page.dart).
* To share your app's data with other apps, [configure `AndroidContentProvider`](#configuring-androidcontentprovider).

### Android 11 package visibility

Android 11 introduced a security mechanism that is called a [package visibility](https://developer.android.com/training/package-visibility).

If you are using `AndroidContentResolver` and trying to access some content provider within a package that is not
[visible by default](https://developer.android.com/training/package-visibility/automatic),
your app will fail to connect to it.

To fix this, add to your `AndroidManifest.xml` a new [`<queries>`](https://developer.android.com/guide/topics/manifest/queries-element) element:

```xml
<manifest>
...
    <queries>
        <package android:name="com.example.app" />
    </queries>
...
</manifest>
```

### Configuring `AndroidContentProvider`

By default, your provider and `MainActivity` run in the same Android process.
Each provider has its own Dart isolate. Its handlers share the main thread
with your UI, so keep synchronous work short to [avoid dropped frames](#threading-and-performance).

1. Use the plugin's `FlutterEngineGroup` in `MainActivity` so the UI and provider
   engines can share resources. This step is optional, but we strongly recommend
   it to reduce startup time and memory use.

   Skip this step if you use `android:process` in `AndroidManifest.xml` to
   [run the provider in a separate process](doc/separate_process.md).
   Engines in different processes can't share a `FlutterEngineGroup`.

* Kotlin

```kotlin
import android.content.Context
import com.nt4f04und.android_content_provider.AndroidContentProvider
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    override fun provideFlutterEngine(context: Context): FlutterEngine? {
        return AndroidContentProvider.getFlutterEngineGroup(this)
                .createAndRunDefaultEngine(this)
    }

    override fun shouldDestroyEngineWithHost() = true
}
```

* Java

```java
import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.nt4f04und.android_content_provider.AndroidContentProvider;

import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;

public class MainActivity extends FlutterActivity {
    @Nullable
    @Override
    public FlutterEngine provideFlutterEngine(@NonNull Context context) {
        return AndroidContentProvider.Companion.getFlutterEngineGroup(this)
                .createAndRunDefaultEngine(this);
    }

    @Override
    public boolean shouldDestroyEngineWithHost() {
        return true;
    }
}
```

These examples create a new UI engine for every activity. Returning `true` from
`shouldDestroyEngineWithHost()` lets Flutter destroy that engine with the activity.
The provider keeps its own engine. If you reuse a UI engine across activities,
let its owner manage its lifetime instead.

2. Subclass `AndroidContentProvider` in native code, setting the authority and Dart entrypoint name you want to use

* Kotlin

```kotlin
package com.example.myapp // <-- replace this with your package

import com.nt4f04und.android_content_provider.AndroidContentProvider

class MyAndroidContentProvider : AndroidContentProvider() {
   override val authority: String = "com.example.myapp.MyAndroidContentProvider"
   override val entrypointName = "exampleContentProviderEntrypoint"
}
```

* Java

```java
package com.example.myapp; // <-- replace this with your package

import com.nt4f04und.android_content_provider.AndroidContentProvider;

import org.jetbrains.annotations.NotNull;

public class MyAndroidContentProvider extends AndroidContentProvider {
    @NotNull
    @Override
    public String getAuthority() {
        return "com.example.myapp.MyAndroidContentProvider";
    }

    @NotNull
    @Override
    public String getEntrypointName() {
        return "exampleContentProviderEntrypoint";
    }
}
```

3. Declare your ContentProvider in the `AndroidManifest.xml`.

* If you want to allow other apps to access the provider unconditionally

```xml
<provider
   android:name=".MyAndroidContentProvider"
   android:authorities="com.example.myapp.MyAndroidContentProvider"
   android:exported="true" />
```

* If you want to make other apps declare `<uses-permission>`

```xml
<provider
   android:name=".MyAndroidContentProvider"
   android:authorities="com.example.myapp.MyAndroidContentProvider"
   android:exported="false"
   android:readPermission="com.example.myapp.permission.READ"
   android:writePermission="com.example.myapp.permission.WRITE" />
```

4. Subclass `AndroidContentProvider` in Dart code and override needed methods

```dart
import 'package:android_content_provider/android_content_provider.dart';

class MyAndroidContentProvider extends AndroidContentProvider {
  MyAndroidContentProvider(String authority) : super(authority);

  @override
  Future<int> delete(
    String uri,
    String? selection,
    List<String>? selectionArgs,
  ) async {
    return 0;
  }

  @override
  Future<String?> getType(String uri) async {
    return null;
  }

  @override
  Future<String?> insert(String uri, ContentValues? values) async {
    return null;
  }

  @override
  Future<CursorData?> query(
    String uri,
    List<String>? projection,
    String? selection,
    List<String>? selectionArgs,
    String? sortOrder,
  ) async {
    return null;
  }

  @override
  Future<int> update(
    String uri,
    ContentValues? values,
    String? selection,
    List<String>? selectionArgs,
  ) async {
    return 0;
  }
}
```

5. Create the Dart entrypoint

```dart
@pragma('vm:entry-point')
void exampleContentProviderEntrypoint() {
  MyAndroidContentProvider('com.example.myapp.MyAndroidContentProvider');
}
```

### Threading and performance

From native Android code, call a local provider on a worker thread and
leave the main thread free to handle the request. In Dart,
`AndroidContentResolver` already runs the native call on a background queue.

* [Troubleshoot slow queries and dropped frames](doc/performance.md).
* [Diagnose and prevent provider deadlocks](doc/deadlocks.md).
* [See which thread waits for the Dart `Future` and why](doc/threading.md).
* [Run a provider in a separate process](doc/separate_process.md) (experimental). Check how this affects memory use, storage and IPC.
