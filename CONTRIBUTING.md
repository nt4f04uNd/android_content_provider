### Before Contributing

1. **Open an Issue First**  
   Always open an issue to discuss your proposed change before writing code. This helps:
   - Avoid duplicate work
   - Ensure alignment with project goals
   - Discuss implementation approaches

   Issues should include:
   - Clear description of the problem/feature
   - Steps to reproduce (for bugs)
   - Screenshots (if applicable)

2. **Wait for Approval**  
   A maintainer will triage your issue and confirm if it should be implemented.

### Dependencies and static analysis

Run these commands from the repository root using the Dart SDK bundled with Flutter.

| Task | Flutter on `PATH` | FVM |
| --- | --- | --- |
| Install dependencies for the plugin, both examples and the integration app | `dart tool/pub_get.dart` | `fvm dart tool/pub_get.dart` |
| Analyze all four packages | `flutter analyze --no-pub` | `fvm flutter analyze --no-pub` |

The script uses `.fvm/flutter_sdk` when present and otherwise finds Flutter on `PATH`.
Errors, warnings and info-level diagnostics all fail the CI check.

### Example APKs

Run `flutter build apk --profile` from `example/` for the resolver app or
`example_provider/` for the provider app. The [CI build matrix](.github/workflows/build_example.yml)
also checks the resolver with the minimum supported Flutter, Gradle, Android Gradle Plugin and Kotlin versions.

### Tests

Run the same Dart unit tests as CI from the repository root. No emulator is required.

```sh
flutter pub get --no-example
flutter test --no-pub --reporter expanded test
```

1. **Manual Testing**  
   Due to [temporary limitations with automated testing (#17)](https://github.com/nt4f04uNd/android_content_provider/issues/17), all contributors must:
   - Launch the app in  `integration_test/` with `flutter run`
   - Verify existing tests pass

2. **Test Maintenance**  
   - Add Dart unit tests in `test/` and device tests in `integration_test/`
   - Update relevant existing tests when changing features
