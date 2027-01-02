import 'dart:io';

/// Resolves dependencies for the plugin and all three apps.
Future<void> main() async {
  final root = Platform.script.resolve('../');
  final flutter = Platform.isWindows ? 'flutter.bat' : 'flutter';
  final localFlutter = File.fromUri(root.resolve('.fvm/flutter_sdk/bin/$flutter'));
  final executable = localFlutter.existsSync() ? localFlutter.path : flutter;

  // Flutter also resolves example/ when run from the plugin root.
  for (final directory in ['.', 'example_provider', 'integration_test']) {
    stdout.writeln('Running flutter pub get in $directory');
    final process = await Process.start(
      executable,
      ['pub', 'get'],
      workingDirectory: root.resolve('$directory/').toFilePath(),
      runInShell: Platform.isWindows,
      mode: ProcessStartMode.inheritStdio,
    );
    final result = await process.exitCode;
    if (result != 0) {
      exitCode = result;
      return;
    }
  }
}
