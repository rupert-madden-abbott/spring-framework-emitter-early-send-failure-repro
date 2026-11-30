# ResponseBodyEmitter never registers its callbacks if replaying an early send fails

If a controller sends on a `ResponseBodyEmitter` before returning it, and writing that data fails once the emitter is
initialized, for example because the client has reset its HTTP/2 stream, the emitter's `onTimeout`, `onError` and
`onCompletion` callbacks never run, even though the request goes on to end.

`ResponseBodyEmitter.initialize` replays the early sends before it registers the callbacks with the handler. When the
replay throws, `initialize` exits and the callbacks are never registered. The exception, an
`AsyncRequestNotUsableException`, is resolved quietly by `DefaultHandlerExceptionResolver`, and the async request stays
open until it times out, without the emitter hearing about it. `ResponseBodyEmitterReturnValueHandler.handleReturnValue`
calls `initializeWithError` only when starting async processing fails, not when `initialize` does.

## Run

Java 17 or later and Maven:

```
mvn test
```

`EarlySendFailureTest` starts Jetty with h2c and a `DispatcherServlet` whose controller returns a
`ResponseBodyEmitter` with a 2 second timeout and registers all three callbacks. The client opens a stream with
Jetty's low-level `HTTP2Client` and sends `RST_STREAM` while the controller is still running. A filter records the
container's `AsyncListener` events, and each test waits for the container's `onComplete` before checking the emitter.

- `resetAfterEarlySend`: the controller sends one item before returning.
- `resetWithoutEarlySend`: the controller sends nothing. This one passes.

The timeout keeps the test independent of a Jetty issue, where a reset received before `service()` returns is never
delivered to the `AsyncListener`; with it the container ends the request by timing it out. With the timeout disabled, as
a long-lived stream would use, the request never ends at all.

## Expected

- `resetAfterEarlySend`: the emitter's `onCompletion` runs when the container completes the request.
- `resetWithoutEarlySend`: the emitter's `onCompletion` runs when the container completes the request.

## Actual

`resetAfterEarlySend` fails: the container times out and completes the request, but none of the emitter's callbacks
run.

```
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 6.792 s <<< FAILURE! -- in repro.EarlySendFailureTest
[ERROR] repro.EarlySendFailureTest.resetAfterEarlySend -- Time elapsed: 3.048 s <<< FAILURE!
org.opentest4j.AssertionFailedError: emitter events [], container events [onTimeout, onComplete] ==> expected: <true> but was: <false>
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0
```

## Versions

Spring Framework 7.0.10, Jetty 12.1.15 (ee11), JDK 27. `ResponseBodyEmitter.initialize` and
`ResponseBodyEmitterReturnValueHandler.handleReturnValue` are unchanged on `main` at 3f9f16a.
