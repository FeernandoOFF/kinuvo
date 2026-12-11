# Client

`sdk` is the transport (`KinuvoClient`), `app` holds Compose-free feature logic (Repositories, ViewModels, immutable state, the `EmbeddedServer` interface), and `ui` is Compose Multiplatform with matching feature packages (`android-computer` is the Android accessibility driver). Client modules never depend on Server, harness, plugin or provider modules; wire types come from `protocol`.

## Shared logic

- Put feature behaviour, validation, Repositories, ViewModels and immutable state in `client/app`. Compose and SwiftUI call the same shared ViewModels; move reusable behaviour out of screens before adding another UI. `client/app` stays free of Compose, UIKit and SwiftUI.
- Co-locate logic by feature in `client/app/src/<feature>` and mirror those feature names in `client/ui` and native UI folders. Views own rendering, input bindings and navigation; transport stays in `client/sdk`.
- Screens pass routes and ids to ViewModels, which reach the Server through `ConnectedServer`. Reuse `ConnectedServer` for connection work and caches.
- Native destinations own ViewModel lifetimes and cancel observations on disposal; selected Compose screens share the app and Server lifetime and hand navigation back to their native host.
- ViewModels expose one state data class with orthogonal fields, using explicit backing fields (`val state: StateFlow<S>` / `field = MutableStateFlow(...)`).
- The embedded Server is just another Server: ViewModels have no special cases for it, only UI labels differ.
- Platform code goes in `expect`/`actual` plus Koin modules in `client/ui`; composables never receive platform dependencies. The shared Koin graph (`appModule`) is in `client/app/src/AppModule.kt`; `client/ui` adds `platformModule`.
- Before adding a SwiftUI feature, observing Kotlin state from Swift or hosting a Compose screen natively, read [the iOS integration guide](../apps/ios/README.md#swiftui-integration-proof).

## Tests

- Shared behaviour: `./gradlew :client:app:jvmTest`. Compose rendering and end-to-end flows against the real in-process Server: `./gradlew :client:ui:jvmTest --tests 'kinuvo.ui.e2e.*'` (screenshots in `client/ui/build/screens/flows/`).
- Tests that call `Dispatchers.setMain` tear down with `store.clearAndJoin()`, then close the `ConnectedServer`, then `Dispatchers.resetMain()`. A connection still finishing after `resetMain` leaks an error into a later test as `UncaughtExceptionsBeforeTest`.
- A few flow steps call `assertScreenshot` instead of `screenshot`, checking the capture against a golden in `client/ui/test@jvm/screens/<name>.<os>.png` (CI's ubuntu is the source of truth; fonts render differently on macOS, so goldens are per OS). Rerecord with `./gradlew :client:ui:jvmTest --tests 'kinuvo.ui.e2e.*' -Pkinuvo.screens.record=true`, or run the `record-screens` workflow for Linux goldens and commit its artifact.
