# Server routes

`serverRoutes()` binds catalog operations to Server services. `Routes.dispatch`
takes a `Call`, operation name and encoded parameters, then returns an `Outcome`.
The route table checks the caller's capabilities before decoding parameters or
running the handler. `respond` encodes results and maps declared errors, invalid
parameters and unexpected failures in one place.

`KernelRuntime` adapts `OperationRuntime` to these routes for both HTTP/SSE and
embedded direct clients. Ordered operations run one at a time per Device. Views
open through `Routes.open`; events, Device receivers and the run inbox retain
their Server-owned lifetimes.

Run `./gradlew :server:rpc:jvmTest` for route completeness and authorization checks.
