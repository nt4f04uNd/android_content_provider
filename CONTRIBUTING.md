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

### Static analysis

Run these commands from the repository root to analyze the plugin and all three apps.
Errors, warnings and info-level diagnostics all fail the CI check.

```sh
flutter pub get --no-example
flutter pub get --directory=example
flutter pub get --directory=example_provider
flutter pub get --directory=integration_test
flutter analyze --no-pub --fatal-warnings --fatal-infos
```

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
